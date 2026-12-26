# Sugar Valley Pool Controllers with the Modbus Generic Binding

Template for Sugar Valley salt chlorinators and pool controllers (Oxilife, Hidrolife, Aquascenic and other Vistapool/NeoPool boxes, also sold as Hayward AquaRite+).
It reads pH, redox, chlorine, conductivity, water temperature, module and relay states, and writes the setpoints and the filtration mode.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=19200, dataBits=8, parity="none", stopBits="1.0", encoding="rtu", id=1 ]
   ```

1. Change `bridge` in `sugar-valley-neopool.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number             Pool_pH     "pH [%.2f]"                 { channel="modbus:generic:neopool:ph" }
   Number:Temperature Pool_Temp   "Water [%.1f °C]"           { channel="modbus:generic:neopool:water-temperature" }
   Switch             Pool_Filter "Filtration (manual)"       { channel="modbus:generic:neopool:filtration-manual" }
   ```

## Does the Template Fit?

Use the RS485 port labelled RF/WIFI; the DISPLAY port belongs to the screen controller.
The `*-module` contacts show which modules the box has. Values of modules it does not have are meaningless; delete those channels.

## Good to Know

- **Settings stay in RAM:** the box saves them every 10 minutes. `save-to-eeprom` saves at once; the EEPROM lasts for about 100,000 writes, so do not save after every change.
- **pH limits:** `ph-upper` must stay above `ph-lower`.
- **Hydrolysis setpoint:** % or g/h depending on the box; it must not exceed `hydrolysis-max`.
- **Redox:** the official document gives the unit as ppm × 100; most boxes show mV. Check the value against the display.
- **Filtration:** `filtration-manual` only works in filtration mode Manual (0); `filtration` shows whether the pump runs.

## Test

Not tested on a device yet. Registers from "Vistapool Europe official registers list and description" v10.23 and the Sugar Valley / Hayward Modbus protocol manual.
If you use it, please report what worked in the openHAB community or in an issue.
