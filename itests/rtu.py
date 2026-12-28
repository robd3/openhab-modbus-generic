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
    values = {3: 25, 7: 50}
    writes = []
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
        if frame(request[:6]) != request or unit not in values or address != 100:
            raise ValueError(f"Unexpected RTU frame or invalid CRC: {request.hex()}")
        if function == 3 and data == 1:
            reply = frame(struct.pack(">BBBH", unit, 3, 2, values[unit]))
        elif function == 6:
            writes.append((unit, data))
            values[unit] = data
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
        if writes != [(7, 60), (3, 30)]:
            raise AssertionError(f"Unexpected RTU writes: {writes}")
    finally:
        os.close(master)
        os.close(slave)
