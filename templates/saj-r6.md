# SAJ R6 Solar Inverters with the Modbus Generic Binding

Template for SAJ R6 three-phase solar inverters over Modbus TCP or RS485.
The R6 3-15K and the R6 17-50K use different register maps, so the file has one Thing for each. It reads grid, inverter output, PV, temperatures, energy counters and the working mode. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:saj "SAJ" [ host="192.168.1.60", port=502, id=1 ]
   ```

1. Change `bridge` in `saj-r6.yaml` to the UID of the bridge, keep the Thing of your model and set `slave` to the address of the inverter.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  SAJ_Power   "Power [%.0f W]"        { channel="modbus:generic:saj-r6-17-50k:power" }
   Number:Energy SAJ_Today   "Today [%.2f kWh]"      { channel="modbus:generic:saj-r6-17-50k:energy-today" }
   Number        SAJ_Mode    "Mode [%s]"             { channel="modbus:generic:saj-r6-17-50k:working-mode" }
   ```

## Does the Template Fit?

Keep the Thing for your model and delete the other: `saj-r6-3-15k` reads the map at 0x4000, `saj-r6-17-50k` the map at 0x6000.
`device-type` (0x8F00) and `rated-power` (0x8F01) are the same on both and help to tell the models apart.

## Good to Know

- **Addresses:** holding registers, protocol addresses (`addressing: 0`), 32-bit values high word first.
- **Leakage and DC injection current:** the unit mA is an assumption from the SAJ documents; check against the inverter display.
- **Grid and inverter side:** `grid-*` (0x4031–0x4045) is measured on the grid side, `inverter-*` (0x4046–0x4054) on the inverter output.
- **Energy counters** are 32 bit, high word first: today at 16575, month 16577, year 16579, total 16581. Reading one register off (for example 16578) mixes two counters and gives jumping values.
- **Battery registers** of the 3-15K map (it is shared with SAJ storage inverters) are left out.
- **Older SAJ inverters** (Sununo Plus, Suntrio Plus, R5) use the map at 0x0100 and are not covered.

## Test

Not tested on a device yet. Registers from the SAJ "Modbus communication protocol R5/R6/C6" (2022) as decoded by [saj-modbus](https://github.com/wimb0/saj-modbus) (MIT License).
If you use it, please report what worked in the openHAB community or in an issue.
