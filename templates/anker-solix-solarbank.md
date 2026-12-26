# Anker SOLIX Solarbank with the Modbus Generic Binding

Template for the Anker SOLIX Solarbank balcony storage over its local Modbus TCP interface.
It reads PV, battery, load and grid values and can write the operating mode, a power setpoint and the SoC limits.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:solarbank "Solarbank" [ host="192.168.1.52", port=502, id=1 ]
   ```

1. Change `bridge` in `anker-solix-solarbank.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  Solarbank_Battery  "Battery power [%.0f W]"    { channel="modbus:generic:solarbank:battery-power" }
   Number        Solarbank_SoC      "SoC [%.0f %%]"             { channel="modbus:generic:solarbank:battery-soc" }
   Number        Solarbank_Mode     "Mode [%s]"                 { channel="modbus:generic:solarbank:operating-mode" }
   ```

## Does the Template Fit?

`model`, `serial-number` and `firmware-version` identify the device. Smart meter, smart plug and wallbox of the Anker system are not covered.

## Good to Know

- **Signed power:** battery and grid power are signed here. The binding splits them into separate import/export and charge/discharge channels.
- **Capability masks:** the binding only writes a setting when `ems-mode-mask` or `capability-mask` says the device supports it. Check these channels before you write.
- **Power setpoint:** `battery-power-setpoint` is written on every command (`write: "always"`) and is limited to -10000 to 10000 W. It needs the operating mode "Third-party control".
- **SoC limits:** charging limit 80-100 %, discharge limit 0-20 %, backup reserve 0-100 %.

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB Anker SOLIX binding (`org.openhab.binding.modbus.ankersolix`).
If you use it, please report what worked in the openHAB community or in an issue.
