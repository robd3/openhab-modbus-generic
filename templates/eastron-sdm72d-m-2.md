# Eastron SDM72D-M-2 with the Modbus Generic Binding

Template for the three-phase MID energy meter Eastron SDM72D-M-2 on RS485.
It reads voltages, currents, power, power factor, frequency and all energy counters. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=9600, dataBits=8, parity="none", stopBits="1.0", encoding="rtu", id=1 ]
   ```

1. Change `bridge` in `eastron-sdm72d-m-2.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  SDM72_Power   "Power [%.0f W]"         { channel="modbus:generic:sdm72:power-total" }
   Number:Energy SDM72_Import  "Import [%.2f kWh]"      { channel="modbus:generic:sdm72:energy-import" }
   Number        SDM72_Code    "Meter code"             { channel="modbus:generic:sdm72:meter-code" }
   ```

## Does the Template Fit?

The protocol document gives the meter code 137 (0x0089) for the SDM72D-M. With an item on `meter-code`, the Thing status warns if the meter reports another one (`expect`).
If your SDM72D-M-2 reports a different code but the values are plausible, remove `expect` from the channel.

## Good to Know

- **Data type:** every measured value is a float32 in two input registers.
- **Single phase:** `system-type` shows 1P2W or 3P4W; on 1P2W the values of L2 and L3 stay 0.
- **Import and export power:** `import-power` and `export-power` are always positive, `power-total` is signed.
- **Reactive values:** add `unit="var"` or `unit="kvarh"` to the item, otherwise openHAB shows W and kWh.
- **Poll intervals:** 10 s for measured values, 60 s for energy, 1 h for system type, serial number and meter code.

## Test

Not tested on a device yet. Registers from the Eastron "SDM72D-M-2 Modbus Protocol".
If you use it, please report what worked in the openHAB community or in an issue.
