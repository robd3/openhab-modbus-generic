# Hager Flow with the Modbus Generic Binding

Template for the Hager Flow energy manager system over Modbus TCP.
It has one Thing per role: EMS, charging station (EVSE), storage, power meter and SG-Ready device.
It writes only the boost mode of the charging station.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:hager "Hager Flow" [ host="192.168.1.55", port=502, id=1 ]
   ```

1. Change `bridge` in `hager-flow.yaml` to the UID of the bridge, and `slave` of every Thing to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  Hager_Grid      "Grid power [%.0f W]"       { channel="modbus:generic:hager-ems:root-main-power-sum" }
   Number:Power  Hager_PV        "PV power [%.0f W]"         { channel="modbus:generic:hager-ems:all-pv-power-sum" }
   Number:Power  Hager_Charging  "Charging [%.0f W]"         { channel="modbus:generic:hager-evse:charging-power-total" }
   ```

## Does the Template Fit?

Each role has its own unit id: EMS 0, EVSE 1-8, storage 0-247 (default 20), power meter 30-37, SG-Ready 50-59.
Copy a Thing for each further charging station, power meter or SG-Ready device and change `slave`. Delete the Things you do not have.

## Good to Know

- **Addresses:** zero based (`addressing: 0`), holding registers, 32- and 64-bit values high word first.
- **Bit lists:** connected charging stations, phase states and EVSE states are contacts with `bit`.
- **Energy:** power meter energy is float64 in Wh; add `unit="kWh"` to the item to show kWh.
- **Identification strings** (vendor, serial number, firmware) are left out; the binding shows them as Thing properties.
- **Gaps:** the binding reads gaps of up to 16 registers along; the template does the same (`maxGap: 16`).

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB Hager binding (`org.openhab.binding.modbus.hager`).
If you use it, please report what worked in the openHAB community or in an issue.
