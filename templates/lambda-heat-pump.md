# Lambda Heat Pumps with the Modbus Generic Binding

Template for Lambda Eureka heat pumps (EU-L series) over the Lambda Modbus TCP interface.
It covers ambient, E-Manager, heat pump, boiler, buffer, solar and heating circuit, each for the first module (index 0).
It writes the PV surplus, room temperatures and setpoints the binding writes.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:tcp:lambda "Lambda" [ host="192.168.1.53", port=502, id=1 ]
   ```

1. Change `bridge` in `lambda-heat-pump.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Temperature Lambda_Flow     "Flow [%.1f °C]"           { channel="modbus:generic:lambda:heat-pump-t-flow" }
   Number             Lambda_COP      "COP [%.2f]"               { channel="modbus:generic:lambda:heat-pump-cop" }
   Number:Power       Lambda_Surplus  "PV surplus [%.0f W]"      { channel="modbus:generic:lambda:emanager-actual-power" }
   ```

## Does the Template Fit?

The addresses follow the Lambda Modbus description: module type × 1000 + index × 100 + register.
For a second heat pump, boiler, buffer, solar module or heating circuit, copy the channels and add 100 to the address.
Delete the channels of modules you do not have.

## Good to Know

- **PV surplus:** Lambda expects `emanager-actual-power` (register 102) to be written regularly, otherwise it falls back. A rule that sends the surplus every few seconds does that; `write: "always"` sends every command.
- **Room temperature:** `heating-circuit-room-device-temperature` (5004) and `actual-ambient-temperature` (2) can be written from an external sensor.
- **Energy counters:** `heat-pump-vdae` and `heat-pump-vdaq` are int32 high word first. If they show nonsense, add `swap: "word"` (the binding has both variants).
- **Operating states:** the states are numbers; the meanings are in the Lambda Modbus description.
- **Temperature differences** (`heat-pump-request-heat-sink`, `buffer-request-heat-sink-temperature-difference`) are in K.

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB Lambda binding (`org.openhab.binding.modbus.lambda`).
If you use it, please report what worked in the openHAB community or in an issue.
