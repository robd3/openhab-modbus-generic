"""Two Modbus RTU units on a private pseudo-terminal, using only the standard library."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import os
import select
import struct
import threading
import tty


def frame(payload):
    crc = 0xffff
    for byte in payload:
        crc ^= byte
        for _ in range(8):
            crc = (crc >> 1) ^ (0xa001 if crc & 1 else 0)
    return payload + crc.to_bytes(2, "little")


def serve(master, stop):
    # Each test has its own register so JUnit can run them in either order.
    values = {address: {3: 25, 7: 50} for address in (100, 101, 102)}
    writes = {address: [] for address in values}
    pending = b""
    while not stop.is_set():
        if not select.select([master], [], [], 0.1)[0]:
            continue
        # Both FC03 and FC06 requests are eight bytes, possibly split across reads.
        pending += os.read(master, 8 - len(pending))
        if len(pending) < 8:
            continue
        request, pending = pending, b""
        unit, function, address, data = struct.unpack(">BBHH", request[:6])
        if frame(request[:6]) != request or address not in values or unit not in values[address]:
            raise ValueError(f"Unexpected RTU frame or invalid CRC: {request.hex()}")
        if function == 3 and data == 1:
            # In the outage scenario, a command to unit 3 controls when unit 7 responds.
            if address == 102 and unit == 7 and values[102][3] in (31, 32):
                continue
            reply = frame(struct.pack(">BBBH", unit, 3, 2, values[address][unit]))
        elif function == 6:
            writes[address].append((unit, data))
            values[address][unit] = data
            if (address, unit, data) == (102, 3, 33):
                values[102][7] = 55
            reply = request
        else:
            raise ValueError(f"Unexpected RTU request: {request.hex()}")
        os.write(master, reply)
    if pending:
        raise ValueError(f"Truncated RTU request: {pending.hex()}")
    return writes


@contextmanager
def virtual_bus():
    master, slave = os.openpty()
    try:
        tty.setraw(slave)
        stop = threading.Event()
        with ThreadPoolExecutor(max_workers=1) as executor:
            peer = executor.submit(serve, master, stop)
            try:
                yield os.ttyname(slave)
            finally:
                stop.set()
                writes = peer.result()
        expected = {
            100: [(7, 60), (3, 30)],
            101: [(7, 60), (3, 30)],
            102: [(3, 31), (3, 32), (3, 33), (7, 65)],
        }
        if writes != expected:
            raise AssertionError(f"Unexpected RTU writes: {writes}")
    finally:
        os.close(master)
        os.close(slave)
