# Sungrow SH Hybrid Inverters with the Modbus Generic Binding

Template for Sungrow SH hybrid inverters (SH-RS, SH-RT and other models with the same register map) over Modbus TCP.
It reads PV, grid, battery, load and backup values and the running state. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:sungrow "Sungrow" [ host="192.168.1.50", port=502, id=1 ]
   ```

1. Change `bridge` in `sungrow-sh-hybrid.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  PV_Power      "PV power [%.0f W]"        { channel="modbus:generic:sungrow:total-dc-power" }
   Number:Power  Load_Power    "Load power [%.0f W]"      { channel="modbus:generic:sungrow:load-power" }
   Number        Battery_Level "Battery level [%.0f %%]"  { channel="modbus:generic:sungrow:battery-level" }
   ```

## Does the Template Fit?

The register map is the one of the Sungrow "Communication Protocol of Residential Hybrid Inverter".
String inverters (SG series) use other registers. If voltages and the running state look plausible, it fits.
On models with fewer MPPTs or without backup, the unused channels read 0; delete them.

## Good to Know

- **Addresses:** register numbers as in the Sungrow document (`addressing: 1`), all input registers.
- **32-bit values:** low word first, hence `swap: "word"`.
- **Temperatures:** the registers hold °C × 10.
- **Running state and flags:** the running state has options, single state bits are switches with `bit`.

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB Sungrow binding (`org.openhab.binding.modbus.sungrow`).
If you use it, please report what worked in the openHAB community or in an issue.
