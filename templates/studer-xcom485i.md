# Studer Innotec Devices via Xcom-485i with the Modbus Generic Binding

Template for Studer Innotec Xtender, VarioTrack, VarioString and BSP over the Xcom-485i Modbus RTU gateway.
It has one Thing per device type and reads measurements and states. It writes nothing.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:serial:xcom485i "Xcom-485i" [ port="/dev/ttyUSB0", baud=9600, dataBits=8, parity="even", stopBits="1.0", encoding="rtu", id=1 ]
   ```

1. Change `bridge` in `studer-xcom485i.yaml` to the UID of the bridge. Check that `slave` of every Thing matches the device address.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:ElectricPotential Studer_Battery_Voltage "Battery voltage [%.1f V]"  { channel="modbus:generic:studer-bsp:battery-voltage" }
   Number                   Studer_SoC             "SoC [%.0f %%]"             { channel="modbus:generic:studer-bsp:state-of-charge" }
   Number:Power             Studer_Output_Power    "Output power [%.2f kW]"    { channel="modbus:generic:studer-xtender:output-active-power" }
   ```

## Does the Template Fit?

Every device answers on its own unit id on the Xcom-485i: Xtender 11-19, VarioTrack 21-35, VarioString 41-55, BSP 61.
Delete the Things of devices you do not have; copy a Thing for a second Xtender or charger.

## Good to Know

- **Data type:** every value is a float32 in two input registers.
- **Addresses:** protocol addresses (`addressing: 0`) as in the Xcom-485i documentation.
- **Modes and states:** operating modes have options, on/off states are switches.
- **Serial settings:** set baud rate, parity and stop bits in the bridge as configured on the Xcom-485i.

## Test

Not tested on a device yet. The registers, scales and units are taken from the openHAB Studer binding (`org.openhab.binding.modbus.studer`).
If you use it, please report what worked in the openHAB community or in an issue.
