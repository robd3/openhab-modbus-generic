# Saia-Burgess Controls ALD1 with the Modbus Generic Binding

Template for the single-phase energy meter SBC ALD1 (unidirectional and bidirectional) on RS485.
It reads energy, voltage, current, power, reactive power and power factor. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=19200, dataBits=8, parity="even", stopBits="1.0", encoding="rtu", id=1 ]
   ```

1. Change `bridge` in `sbc-ald1.yaml` to the UID of the bridge, and `slave` to the address of the meter.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Power  ALD1_Power   "Power [%.0f W]"       { channel="modbus:generic:ald1:active-power" }
   Number:Energy ALD1_Energy  "Energy [%.2f kWh]"    { channel="modbus:generic:ald1:total-energy" }
   ```

## Does the Template Fit?

Other SBC meters (AWD3, ALE3) use more registers. If voltage and power look plausible, it fits.

## Good to Know

- **Addresses:** register numbers as in the SBC documentation (`addressing: 1`).
- **Register 30:** partial energy on a unidirectional meter, fed back energy on a bidirectional one.
- **Serial settings:** check baud rate and parity in the meter; the example uses 19200 baud, even parity.
- **Reactive power:** add `unit="var"` to the item, otherwise openHAB shows it in W.

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB SBC binding (`org.openhab.binding.modbus.sbc`).
If you use it, please report what worked in the openHAB community or in an issue.
