# Eletechsup R421B16 with the Modbus Generic Binding

Template for the relay board Eletechsup R421B16 with 16 relays on RS485.
Every relay is one `Switch` channel, without rules or transformations.

## Setup

1. A serial bridge for the RS485 bus. All devices on the bus share it.

   ```java
   Bridge modbus:serial:rs485 "RS485" [ port="/dev/ttyUSB0", baud=9600, dataBits=8, parity="none", stopBits="1.0", encoding="rtu", id=1 ]
   ```

1. Change `bridge` in `eletechsup-r421b16.yaml` to the UID of the bridge, and `slave` to the address on the DIP switches.
1. Create items for the relays you use:

   ```java
   Switch Valve1 "Valve 1" { channel="modbus:generic:r421b16:relay1" }
   ```

## Registers

Relay N is holding register N, there is no relay 0.
The board uses other values for the command than for the state:

|     | Written (function 6) | Read (function 3) |
|-----|----------------------|-------------------|
| on  | 256 (0x0100)         | 1                 |
| off | 512 (0x0200)         | 0                 |

This is what `commandOn`, `commandOff` and `stateOn` are for.
`write` is `always`, because the value in the register is never equal to a command.

## Good to Know

- **No automatic switch-off:** a relay stays on if openHAB stops or the bus fails. If that can do harm, e.g. with irrigation valves, limit the time outside openHAB as well.
- **Outage:** if the board does not answer, a command is tried three times, then the item goes back to its last known state.

## Test

- **Real board, 5.3.0-beta2:** over a Modbus TCP to RTU relay, with the valves disconnected.
  Every relay was switched on and off by its item. Each time only this relay changed, and it read back 1 and 0.
- **Simulated board:** several commands at once and an outage.
