# Kermi x-center with the Modbus Generic Binding

Template for the Kermi x-center heat pump controller (x-change dynamic) over Modbus TCP.
It reads temperatures, COP, power, working hours, the global state, alarm and PV modulation values. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:kermi "Kermi x-center" [ host="192.168.1.54", port=502, id=40 ]
   ```

1. Change `bridge` in `kermi-xcenter.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Temperature Kermi_Outside "Outside [%.1f °C]"       { channel="modbus:generic:kermi:temperature-sensor-outside" }
   Number             Kermi_State   "State [%s]"              { channel="modbus:generic:kermi:global-state-id" }
   Number:Power       Kermi_Power   "Electric power [%.0f W]" { channel="modbus:generic:kermi:electric-power" }
   ```

## Does the Template Fit?

The x-center answers on unit id 40, in a cascade the next heat pumps on 41, 42 and so on.
The PV modulation registers (300-303) exist only when PV modulation is set up in the x-center; delete these channels otherwise.

## Good to Know

- **Addresses:** the template uses the protocol addresses the binding sends (`addressing: 0`).
- **Requests:** `maxGap: 0` reads each group on its own like the binding does.
- **Poll interval:** the binding warns against intervals below 2 s; the template polls every 30 s, working hours every hour.
- **Global state:** the options show the state as text (Standby, Heating, Defrost, ...).

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB Kermi binding (`org.openhab.binding.modbus.kermi`).
If you use it, please report what worked in the openHAB community or in an issue.
