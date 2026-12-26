# FoxESS MQ2200 with the Modbus Generic Binding

Template for the FoxESS MQ2200 (Avocado) balcony storage inverter over Modbus TCP.
It reads PV, battery, grid, EPS values, alarms and status bits. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:foxess "FoxESS" [ host="192.168.1.51", port=502, id=1 ]
   ```

1. Change `bridge` in `foxess-mq2200.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  Fox_PV_Power     "PV power [%.0f W]"         { channel="modbus:generic:foxess:pv-power" }
   Number        Fox_Battery      "Battery [%.0f %%]"         { channel="modbus:generic:foxess:battery-level" }
   String        Fox_Model        "Model [%s]"                { channel="modbus:generic:foxess:model" }
   ```

## Does the Template Fit?

`model` shows the model name of the inverter. Other FoxESS inverters (H1, H3, KH) use a different register map.

## Good to Know

- **Addresses:** protocol addresses (`addressing: 0`), holding registers, 32-bit values high word first.
- **Gaps:** some registers between 39000 and 49999 cannot be read and make a whole request fail. `maxGap: 0` keeps each group in its own request.
- **Inverter power:** -30000 means "no value" and is shown as UNDEF (`nanValue`).
- **Status bits:** standby, operation and fault are contacts on register 39063.

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB FoxESS binding (`org.openhab.binding.modbus.foxinverter`).
If you use it, please report what worked in the openHAB community or in an issue.
