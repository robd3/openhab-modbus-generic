# Allen-Bradley PowerFlex 4M with the Modbus Generic Binding

Template for the Allen-Bradley PowerFlex 4M variable frequency drive (catalog numbers 22F-..., e.g. 22F-D2P5N113) on its RS485 (DSI) port.
It starts and stops the drive, sets the frequency reference and the ramp times, and reads the output frequency, current and voltage, the status bits, fault codes, run time and drive temperature.

## Setup

1. A bridge to the device.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=9600, dataBits=8, parity="none", stopBits="1.0", encoding="rtu", id=100 ]
   ```

1. Change `bridge` in `allen-bradley-powerflex-4m.yaml` to the UID of the bridge, and `slave` to the unit id of the device.
1. Create items for the channels you need. Only channels with an item are polled.

   ```java
   Switch           VFD_Run     "Run"                       { channel="modbus:generic:powerflex4m:run" }
   Number:Frequency VFD_Ref     "Reference [%.1f Hz]"       { channel="modbus:generic:powerflex4m:frequency-reference" }
   Number:Frequency VFD_Freq    "Output [%.1f Hz]"          { channel="modbus:generic:powerflex4m:output-frequency" }
   Number           VFD_Error   "Error [%s]"                { channel="modbus:generic:powerflex4m:error-code" }
   ```

## Does the Template Fit?

The PowerFlex 4 and 40 use the same RS485 (DSI) registers, so the template probably works there too, but the parameter numbers differ.
If every value is off by one register, your master counts from 1: set `addressing: 1` (the manual mentions both).

## Good to Know

- **Drive settings:** set P106 [Start Source] and P108 [Speed Reference] to 5 "RS485 (DSI) Port". The node address is C303 (default 100), baud rate C302, format C306.
- **Run switch:** reads bit 1 (running) of the logic status 8448 and writes to the logic command 8192 (`commandAddress`): ON sends 18 (start + forward), OFF sends 1 (stop).
- **Logic command:** `logic-command` writes other commands: start reverse (34), jog (4), clear faults (8).
- **Frequency reference:** 0.1 Hz steps; the drive limits it to P104/P105.
- **Ramp times:** register = parameter number. P109 [Accel Time 1] is 39 according to the manual; P110 [Decel Time 1] at 40 is derived from that, check it once.
- **Display parameters** d002–d022 are read from registers 2–22. `elapsed-run-time` counts in steps of 10 h.
- **Writes to parameters** go to non-volatile storage unless C307 [Comm Write Mode] is set to RAM; avoid writing them often.

## Test

Not tested on a device yet. Registers from the PowerFlex 4M user manual 22F-UM001D-EN-E, appendix C.
If you use it, please report what worked in the openHAB community or in an issue.
