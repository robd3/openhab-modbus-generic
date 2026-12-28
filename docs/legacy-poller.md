# Compare a legacy poller with a Generic Thing

Start with one read-only poller on an existing bridge.
Use temporary Items with new names and leave the original links in place while you compare values.
Running both readers increases traffic on the bus.
Check that the device tolerates the extra requests and that reads have no side effects.

## Example meter

This illustrative meter reports two firmware bytes and a 32-bit pulse counter in three holding registers.
The low word of the counter comes first.
The legacy poller sits under the TCP bridge `modbus:tcp:plant`.

```java
Bridge poller meter [ start=100, length=3, refresh=5000, type="holding" ] {
    Thing data minor [ readStart="100.0", readValueType="uint8" ]
    Thing data major [ readStart="100.1", readValueType="uint8" ]
    Thing data pulses [ readStart="101", readValueType="uint32_swap" ]
}
```

Add the following file to the openHAB YAML configuration.
The Generic Thing uses the existing bridge and inherits its unit ID.
Linking the three temporary Items gives the binding a reason to poll all three registers.

```yaml
version: 1
things:
  modbus:generic:plant:metercheck:
    bridge: modbus:tcp:plant
    config: { scanInterval: 5, addressing: 0 }
    channels:
      minor:
        itemType: Number
        config: { address: 100, dataType: uint8 }
      major:
        itemType: Number
        config: { address: 100, dataType: uint8, swap: byte }
      pulses:
        itemType: Number
        config: { address: 101, dataType: uint32, swap: word }
items:
  MeterMinorCheck:
    type: Number
    channel: modbus:generic:plant:metercheck:minor
  MeterMajorCheck:
    type: Number
    channel: modbus:generic:plant:metercheck:major
  MeterPulsesCheck:
    type: Number
    channel: modbus:generic:plant:metercheck:pulses
```

For a response of `0x1234 0x0002 0x0001`, the firmware major version is 18 and the minor version is 52.
The counter reads 65538 because the upper word contributes 65536 and the lower word contributes 2.
Check the actual request as well as the decoded values.
With these links, expect FC03 at address 100 for three registers every five seconds.

## Mapping checks

| Legacy setting | Generic equivalent or check |
|---|---|
| `refresh=5000` | `scanInterval: 5` in seconds. Zero requests an initial read for a linked readable channel. |
| `readStart="100.3"` with `bit` on a holding register | `address: 100, bit: 3` on a Switch channel. |
| `readStart="100.1"` with `uint8` | `address: 100, dataType: uint8, swap: byte` selects the upper byte. |
| `float32_swap` | `dataType: float32, swap: word` reverses the order of the two words. |
| `readTransform` or a transformation profile | Check units, scaling, sentinel values and rounding using known samples. Apply each conversion once. |
| `updateUnchangedValuesEveryMillis` | Convert milliseconds to seconds for `updateUnchangedInterval`. Both default to one second. A channel can override the Thing setting. |

A Generic block follows the linked channels.
Removing both firmware links can shrink the request to registers 101 and 102.
A channel refresh can read only that channel.
Keep a legacy poller if the device requires the full window on every request.
Compare behavior during a communication failure and recovery before changing any production links.
To abandon the comparison, remove the new YAML file.
This example leaves writers and existing automation unchanged.
