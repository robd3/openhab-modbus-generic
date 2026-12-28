# Schneider PowerTag and Acti9 Smartlink with the Modbus Generic Binding

Template for PowerTag energy sensors and for breakers on an Acti9 Smartlink, behind one Modbus TCP gateway (here an EcoStruxure Panel Server PAS600L).

`schneider-powertag-smartlink.yaml` contains three Things:

| Thing          | Device                                                                               |
|----------------|--------------------------------------------------------------------------------------|
| `powertag-3p`  | PowerTag on a three-phase circuit: currents, voltages, power, power factor, energy    |
| `powertag-1p`  | PowerTag on a single-phase circuit                                                   |
| `smartlink`    | Breaker on channel 1 of a Smartlink: state, order, tripped, counters                 |

## Setup

1. One Modbus TCP bridge to the gateway for all devices, port 502. Change `bridge` in the YAML file to its UID.

   ```java
   Bridge modbus:tcp:gateway "Modbus Gateway" [ host="192.168.1.50", port=502, id=1, timeBetweenTransactionsMillis=60 ]
   ```

2. Copy the Thing of each device you have, and give every copy its own UID and unit id (`slave`). The unit ids are in the settings of the gateway.
3. Smartlink: for the breaker on channel N (1 to 11), add 40 × (N - 1) to every address, e.g. 14240 and 14241 for channel 2.
4. Link `breaker1` and `breaker1-order` to the same item:

   ```java
   Switch Breaker1 "Breaker 1" { channel="modbus:generic:smartlink:breaker1", channel="modbus:generic:smartlink:breaker1-order", autoupdate="false" }
   ```

## Good to Know

- **Energy:** register 3203 (`energy`) adds both directions. `energy-delivered` (3207) and `energy-received` (3211) are the two parts. Which one counts the consumption depends on the mounting direction of the PowerTag, and so does the sign of `power`.
- **No value:** a PowerTag reports NaN for values it does not have, these channels become `UNDEF`.
- **An order is not a movement:** the Smartlink accepts an order and clears the register, even if the breaker does not move. Only `breaker1` and `breaker1-cycles` show what the breaker did. `breaker1-order-failed` only shows that the gateway did not take the order.
- **Remote control RCA iC60:** it only follows orders if its selector allows remote control.
- **Alarm rules:** if a rule reacts to a breaker that goes to `OFF`, set `errorPolicy: keepLast`, so that the item keeps its value during an outage of the gateway.

## Moving from Pollers and Data Things

A house with 14 PowerTags and 3 Smartlinks was moved this way.
The items kept their names, so rules, charts and history went on.

|                    | Before                                              | After                       |
|--------------------|-----------------------------------------------------|-----------------------------|
| Things             | 296 (17 `tcp`, 81 `poller`, 198 `data`)              | 18 (1 `tcp`, 17 `generic`)  |
| Transformations    | 2 scripts                                           | none                        |

| Poller and data Things                                     | Generic Thing                                                                  |
|------------------------------------------------------------|--------------------------------------------------------------------------------|
| one `tcp` bridge per unit id                               | one bridge, `slave` on the Thing                                               |
| `refresh` of the poller, in ms                             | `scanInterval` of the Thing or channel, in seconds                             |
| `start` and `length` of the poller                         | calculated, `maxGap` joins registers with a gap                                |
| `type` of the poller                                       | `inputType` of the channel                                                     |
| `readStart="3059"`, `readValueType="float32"`              | `address=3059`, `dataType="float32"`                                           |
| `readStart="14240.0"`, `readValueType="bit"`               | `address=14240`, `bit=0`                                                       |
| script that divides by 1000                                | `scale=0.001`                                                                  |
| `writeStart="14241"` and a script that writes 2 or 1       | `commandAddress=14241`, `commandOn=2`, `commandOff=1`, `write="always"`               |
| channel `lastReadError`, `lastWriteSuccess`, ...           | `timestamp` channel                                                    |
| `updateUnchangedValuesEveryMillis`, 1 second by default    | `updateUnchangedInterval`, 1 second by default                                 |

Steps that worked well:

1. Add the generic Thing of one device next to the old Things, with new items, and compare both for a while.
2. Change the links of the real items, device by device.
3. Remove the old Things.

If rules use the last update to check that a meter is alive, allow for both the poll interval and `updateUnchangedInterval`. The house uses the default of `1` second.

## Test

- **Side by side:** one PowerTag was read with the old and the new configuration for 9 hours. The largest differences were 0.02 A, 0.9 V and 0.002 kW, no value was missing.
- **Energy registers:** on three PowerTags, 3203 was exactly the sum of 3207 and 3211.
- **Move:** the 208 linked items had the same values and the same update rate before and after it.
- **Simulated gateway:** both configurations sent the same orders to the breakers, and showed the same values during an outage.
- **Not proven:** switching a real breaker. The gateway accepted an order to open, but the breaker did not move, with the old Things as well as with the new one. The selector of its remote control still has to be checked.
