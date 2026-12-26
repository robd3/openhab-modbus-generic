# Eastron SDM120 with the Modbus Generic Binding

Template for the single-phase energy meter Eastron SDM120-Modbus on RS485.
It covers all measured values of the meter, and reads its measurement mode, serial number and meter code.
It writes nothing.

## Setup

1. A serial bridge for the RS485 bus. All devices on the bus share it.
   The meter is delivered with 2400 baud, no parity, one stop bit and meter ID 1.
   The example expects that you changed the meter to 9600 baud.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=9600, dataBits=8, parity="none", stopBits="1.0", encoding="rtu", id=1 ]
   ```

1. Change `bridge` in `eastron-sdm120.yaml` to the UID of the bridge, and `slave` to the ID of the meter.
   For more than one meter, copy the Thing and give every copy its own UID and `slave`.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  Meter_Power  "Power [%.1f W]"     { channel="modbus:generic:sdm120:power" }
   Number:Energy Meter_Energy "Energy [%.3f kWh]"  { channel="modbus:generic:sdm120:energy-total" }
   Number        Meter_Code   "Meter code"         { channel="modbus:generic:sdm120:meter-code" }
   ```

## Does the Template Fit?

An SDM120 has the meter code 32 (0x0020) according to the manual, but some report 4 (0x0004), like the meter of the test below.
With an item on `meter-code`, the Thing status warns if the meter reports another one.
Other Eastron meters use some of the same registers, so a few plausible values do not prove that it is an SDM120.

## Good to Know

- **Total energy:** `measurement-mode` shows what `energy-total` adds up: import, import + export (default), or import - export.
- **Reactive and apparent values:** add `unit="var"`, `unit="kvarh"` or `unit="VA"` to the item, otherwise openHAB shows them in W and kWh.
- **Poll intervals:** 10 s for voltage, current, power and frequency, 60 s for energy and demand, 1 h for mode, serial number and meter code.
- **Request size:** a value has two registers, and the meter refuses to read half of one. All values have even addresses, so the blocks always fit.

## Test

- **Real meter, 5.3.0-beta2:** an SDM120 with software version 1.05 and meter code 4 on RS485 with 9600 baud, over a Modbus TCP to RTU relay.
  All 24 channels had plausible values, and there were no read errors.
  Voltage, current, power and total energy matched the existing poller and data Things.
- **Simulated meter:** a wrong meter code shows the warning.
