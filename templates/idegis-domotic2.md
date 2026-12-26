# Idegis Domotic 2 with the Modbus Generic Binding

Template for the pool controller Idegis Domotic 2 with salt electrolysis and pH module.
It reads status, alarms and measurements, and writes the production setpoint, the pH setpoint and the mode of output 1, e.g. for the pool pump.

## Setup

1. A serial bridge for the RS485 bus.
   The factory settings of the controller are 9600 baud, even parity and address 2.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=9600, dataBits=8, parity="even", stopBits="1.0", encoding="rtu", id=2, timeBetweenTransactionsMillis=35 ]
   ```

1. Change `bridge` in `idegis-domotic2.yaml` to the UID of the bridge, and `slave` to the address of the controller.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Number:Temperature   Pool_Temperature  "Water temperature [%.1f °C]"  { channel="modbus:generic:idegis-domotic2:temperature" }
   Number               Pool_pH           "pH [%.2f]"                    { channel="modbus:generic:idegis-domotic2:ph" }
   Number:Dimensionless Pool_Setpoint     "Production setpoint [%d %%]"  { channel="modbus:generic:idegis-domotic2:setpoint", unit="%" }
   Number               Pool_Pump_Mode    "Pump mode"                    { channel="modbus:generic:idegis-domotic2:output1-mode" }
   Number               Pool_Manufacturer "Manufacturer id"              { channel="modbus:generic:idegis-domotic2:manufacturer" }
   ```

With an item on `manufacturer`, the Thing status warns if the device is not made by Idegis.

## Good to Know

- **Without water flow:** temperature and pH show the water in the pipe, not in the pool. Rules should wait a few minutes after the start of the pump.
- **Measurement status:** `ph` and `salt` are only valid while `ph-status` and `salt-status` are 0. The channels do not become `UNDEF`, so check the status in rules.
- **Output 1:** `output1-mode` has the upper two bits of its register, the other bits belong to the weekly program. The binding keeps them.
- **pH setpoint:** the limits 7.0 to 7.8 are the control range from the manufacturer's table.
- **pH pump stop:** `ph-pump-stop` shows it, but the template has no channel to reset it. Look for the cause and reset it on the controller.
- **Clock:** the weekly program and the counters of the day follow the clock of the controller. `clock-hour` and `clock-minute` show if it is wrong, it can only be set on the controller.

## Test

- **Real controller:** a Domotic 2 without water flow, over a Modbus TCP to RTU relay.
  With 5.3.0-beta2, all channels had values, without read errors.
  With 5.3.0-alpha2, both setpoints and all three modes of output 1 were written, read back and set back, and the other bits of the output register did not change.
- **Simulated controller, 5.3.0-beta2:** writing with `minValue`, `maxValue`, `step` and `options`. Commands outside the limits were not written.
- **Not tested yet:** measurements with water flow, the pool is closed for the winter.
