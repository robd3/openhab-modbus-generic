# Modbus Generic Binding

This extension adds a generic Modbus device to the [Modbus Binding](https://www.openhab.org/addons/bindings/modbus/).
One Thing describes a complete device: every register is a channel with its address and data type.
The binding merges neighbouring registers into as few read requests as possible and polls only channels that are linked to an item.

Install it from the Add-on Store in Main UI (openHAB 5.3, Modbus Binding required).
Release notes, questions and reports: [Modbus Generic Binding (BETA)](https://community.openhab.org/t/modbus-generic-binding-beta-5-3-0-6-0-0/171662) on the Add-on Marketplace.

Highlights:

- one Thing per device instead of pollers plus one data Thing per register
- parameter names follow the Home Assistant Modbus integration, so existing register lists are easy to transfer
- automatic or manual grouping of registers into read blocks, with an individual poll interval per channel
- adaptive splitting: if a device rejects a block (illegal data address), the block is split and the split point is remembered
- scaling, offset, NaN values, units of measurement, bit fields and split counters per channel
- write modes `never`, `always`, `on-change` (skips writes of values the register already holds) and `only`, with limits, step, options, read-back and a separate command register
- fast `OFFLINE` detection after 3 failed reads and a failed check, not delayed by rarely polled blocks

Use `readTransform` for binary records.
The `poller` and `data` Things also support custom read/write layouts.
This binding is meant for devices with many registers, where one `poller` and one `data` Thing per value would be hard to maintain.

See [Compare a legacy poller with a Generic Thing](docs/legacy-poller.md) for a read-only example with byte and word ordering.

## Supported Things

| Thing type | Description                                                           |
|------------|-----------------------------------------------------------------------|
| `generic`  | A Modbus device whose registers are defined as channels on the Thing. |

The Thing needs a `tcp` or `serial` bridge of the Modbus Binding, which holds the connection settings (host, port, baud rate, parity, ...).

### Creating a Thing in Main UI

1. Create the `tcp` or `serial` bridge of the Modbus Binding first, if you don't have one yet.
1. Add a Thing (**+**), select **Modbus Binding** (not the Modbus Generic Binding entry of the Add-on Store) and choose **Modbus Generic Device**.
1. Select the bridge and save.
1. To start from a [device template](#device-templates), open the Thing's **Code** tab, paste the template's YAML, keep your Thing UID and bridge, and save.

### Two devices on one TCP gateway

For example, two fans expose speed at holding register 100 on different unit IDs.
The first Thing inherits unit ID 1 from the existing TCP bridge.
The second overrides it with `slave: 7`.
Each Thing reads and writes its own fan even though the addresses match.

```yaml
version: 1
things:
  modbus:generic:plant:first:
    bridge: modbus:tcp:plant
    channels:
      speed:
        itemType: Number
        config: { address: 100, write: always, min: 0, max: 100 }
  modbus:generic:plant:second:
    bridge: modbus:tcp:plant
    config: { slave: 7 }
    channels:
      speed:
        itemType: Number
        config: { address: 100, write: always, min: 0, max: 100 }
items:
  FirstFanSpeed:
    type: Number
    channel: modbus:generic:plant:first:speed
  SecondFanSpeed:
    type: Number
    channel: modbus:generic:plant:second:speed
```

Check the unit IDs and permitted speed range for your devices before enabling writes.
Sending `60` to `SecondFanSpeed` writes 60 to register 100 on unit 7.

## Discovery

There is no discovery: a Modbus device does not tell which registers it has.
Create the Thing in a file or in the UI, or start from a [device template](#device-templates).
With `expect`, a template checks after the start that it fits the connected device, e.g. by its model number, and the Thing status reports a mismatch.

## Thing Configuration

| Parameter                 | Type    | Default | Description                                                                                                  |
|---------------------------|---------|---------|--------------------------------------------------------------------------------------------------------------|
| `slave`                   | integer |         | Unit ID. If empty, the ID of the bridge is used. Devices on one bus or gateway share one bridge, each Thing with its own `slave`. |
| `scanInterval`            | decimal | 30      | Default poll interval in seconds, for example `0.5`. `0`: read once at the start and on a `REFRESH` command. |
| `addressing`              | integer | 0       | `0`: protocol address (as in Home Assistant), `1`: register number from a data sheet.                        |
| `swap`                    | text    | none    | Default byte/word order: `none`, `byte`, `word`, `word_byte`.                                                |
| `blocks`                  | text    | auto    | `auto` groups neighbours. Both `manual` and `off` group only explicitly named blocks.               |
| `maxBlockRegisters`       | integer | 120     | Maximum size of automatic groups in registers. A single value is always read in full.               |
| `maxGap`                  | integer | 0       | Maximum number of unused registers that automatic grouping may read between channels.               |
| `adaptive`                | boolean | true    | Split a block that the device rejects, or that times out while other blocks answer.                          |
| `maxTries`                | integer | 3       | Tries per request.                                                                                           |
| `writeMaxTries`           | integer |         | Tries per write. If empty, `maxTries` is used.                                                               |
| `writeMultiple`           | boolean | false   | Write single coils and registers with function 15 and 16 instead of 5 and 6.                                 |
| `errorPolicy`             | text    | undef   | Default for failed reads. `undef` posts UNDEF when a block fails or the device goes offline. `keepLast` leaves the value alone. |
| `updateUnchangedInterval` | decimal | 1       | Minimum seconds between unchanged updates. `0` posts every successful poll.                               |

The Thing and individual channels accept `scanInterval` in seconds with millisecond steps.
For example, set the Thing to `5` and a fast power channel to `0.125` to poll that channel every 125 ms.
The minimum positive interval is 10 ms.
Polls follow the clock: with `scanInterval: 30` a block is read every 30 s, however long each request takes.
While the previous read of a block is still running, for example during retries, that poll is skipped.
The legacy `poller` Thing instead waits the interval after each request, so its polls drift.

## Channels

The user adds one channel for each value of the device.
The channel type defines the item type:

| Channel type            | Item type     | Description                                                              |
|-------------------------|---------------|--------------------------------------------------------------------------|
| `number`                | Number        | Numeric value; `Number:<dimension>` if a unit is configured.             |
| `switch`                | Switch        | Non-zero value or set bit is `ON`.                                       |
| `contact`               | Contact       | Non-zero value or set bit is `OPEN`.                                     |
| `dimmer`                | Dimmer        | Value from 0 to 100 after scaling; `ON` is written as 100, `OFF` as 0.   |
| `rollershutter`         | Rollershutter | Value from 0 to 100 after scaling; `UP` is written as 0, `DOWN` as 100.  |
| `string`                | String        | ASCII or hexadecimal register data.                                     |
| `timestamp`             | DateTime      | When another channel was read or written, see [Timestamps](#timestamps). |

In a file, a channel can also be declared with one of these item types instead of the channel type, see the [YAML example](#yaml-file).

All channel types except `timestamp` share these parameters:

| Parameter           | Type    | Default | Description                                                                                                                      |
|---------------------|---------|---------|----------------------------------------------------------------------------------------------------------------------------------|
| `inputType`         | text    | holding | Register table: `holding`, `input`, `coil`, `discrete_input`.                                                                    |
| `address`           | text    |         | Register address or a read-only comma-separated list in value order, interpreted according to `addressing`. |
| `skipGaps`          | boolean | false   | Read the contiguous ranges of an address list separately. |
| `readTransform`     | text    |         | Transformation chain for a read-only `hex` record. Separate steps with `∩`.                                                              |
| `dataType`          | text    | int16   | `int8`, `uint8`, `int16`, `uint16`, `int32`, `uint32`, `int64`, `uint64`, `float16`, `float32`, `float64`, `string`, `hex`.             |
| `swap`              | text    |         | Overrides the Thing's `swap`.                                                                                                    |
| `scale`             | decimal | 1       | Factor applied to the raw value.                                                                                                 |
| `offset`            | decimal | 0       | Added after scaling.                                                                                                             |
| `precision`         | integer |         | Number of decimals.                                                                                                              |
| `nanValue`          | text    |         | Raw values that mean "no value", separated by commas, e.g. `0x8000` or `0x8000,0x9000`; the channel becomes `UNDEF`. With `bit`, the value of these bits, or of the whole register if it does not fit into them.|
| `unit`              | text    |         | Unit of the value, e.g. `W`, `kWh`, `°C`, `%`.                                                                                   |
| `count`             | integer |         | Number of registers for `string` or `hex`, at most 125.                                                                                   |
| `bit`               | integer |         | Lowest bit that the channel uses, `0` is the least significant bit. If empty, the channel uses the whole value.                  |
| `registerFactor`    | integer |         | For `uint32` and `uint64`: weight of each register relative to the next one, see [Counters Split into Parts](#counters-split-into-parts). If empty, 65536. |
| `bitLength`         | integer | 1       | Number of bits starting at `bit`, an unsigned number.                                                                            |
| `commandOn`         | decimal |         | Raw value written for `ON`. If empty, `1`.                                                                                       |
| `commandOff`        | decimal |         | Raw value written for `OFF`. If empty, `0`.                                                                                      |
| `stateOn`           | decimal |         | Raw value read as `ON` or `OPEN`. If empty, `commandOn` if one of the two values above is set and neither `commandAddress` nor `commandBit` is set, otherwise every value except `0`. |
| `scanInterval`      | decimal |         | Poll interval in seconds; overrides the Thing's value. `0`: read once at the start and on a `REFRESH` command.                   |
| `errorPolicy`       | text    | Thing   | Override the Thing's read error policy with `undef` or `keepLast`. |
| `updateUnchangedInterval` | decimal | Thing   | Seconds before repeating an unchanged value. Set to `0` to post every successful poll. |
| `write`             | text    | never   | `never`, `always`, `on-change`, `only` (see [Writing](#writing)).                                                                |
| `writeSettleTime`   | decimal | 0       | Seconds to suppress repeats of the previous state while a write is pending and again after success. Zero disables settling. |
| `commandAddress`    | integer |         | Address for commands. Required when changing tables. See [Different Registers for State and Command](#different-registers-for-state-and-command). |
| `commandType`       | text    | auto    | Write table. Use `holding` or `coil` to override the table inferred from `inputType`. |
| `commandBit`        | integer |         | Lowest bit to write in a holding register. Bit 0 is the least significant bit. |
| `commandBitLength`  | integer |         | Number of bits written as an unsigned value. Requires `commandBit` and defaults to 1 when it is set. |
| `expect`            | text    |         | Values of a fitting device, separated by commas, after `scale` and `offset` and without unit, see [Device Templates](#device-templates). |
| `expectAvailable`   | boolean | false   | Report it if the device has no value for this channel (`nanValue`). |
| `min`               | decimal |         | Lowest value a command may write, after `scale` and `offset` and in `unit`. If empty, no limit. |
| `max`               | decimal |         | Highest value a command may write, like `min`. |
| `step`              | decimal |         | Commands are rounded to a multiple of `step`, counted from `min` or 0, in the same units. If empty, no rounding. |
| `options`           | text    |         | Values with a meaning, e.g. `1=Standby,3=Comfort`, after `scale` and `offset`, see [Options](#options). |
| `verify`            | boolean | false   | Read the register again after a write.                                                                                           |
| `verifyDelay`       | decimal | 0.5     | Seconds to wait after a successful write before reading back the state when verify is enabled. |
| `block`             | text    |         | Name of a read block. Channels with the same name are read together, `none` reads the channel alone. Channels with another `scanInterval` get a request of their own under the same name. |

### Expiring a Slow-Changing Reading

Each register channel inherits both settings independently.
The Thing defaults to `errorPolicy: undef` and `updateUnchangedInterval: 1` (one second).
An unchanged value is posted on the first successful poll at least one second after the last update.
Changed values are posted immediately.
This setting does not change the polling frequency.
To keep the previous ten-minute interval, set `updateUnchangedInterval: 600` on the Thing.
Channels in the same read block can use different settings.

For example, a tank level may stay constant all day.
On an existing TCP bridge named `plant`, poll every five seconds and allow a minute without updates before the level becomes UNDEF.
The pump speed uses the Thing defaults.

```yaml
version: 1
things:
  modbus:generic:plant:tank:
    bridge: modbus:tcp:plant
    config: { scanInterval: 5 }
    channels:
      level:
        itemType: Number
        config: { address: 100, errorPolicy: keepLast, updateUnchangedInterval: 0 }
      speed:
        itemType: Number
        config: { address: 101 }
items:
  TankLevel:
    type: Number
    channel: modbus:generic:plant:tank:level
    metadata:
      expire: { value: "1m" }
```

Every successful poll updates `TankLevel`, even when the value is unchanged.
Setting the interval to `0` keeps this true even if you later poll faster than once a second.
With `keepLast`, a failed read leaves the Item alone even if the Thing goes OFFLINE.
Choose an expiry longer than the expected time between updates, including retries.
Expire runs on the Item, so updates from other sources and, by default, commands can also restart the timer.

### Keeping Reads Away from a Command Register

Suppose a fan controller reports speed at holding register 10 and load at 12.
It accepts a speed command at 11 but rejects any read that includes 11.
A channel with `write: only` has no state poll of its own.
A read of 10 through 12 would still include 11.

With automatic grouping, leave `maxGap` at 0 to avoid unused registers.
If other readings on this device need a larger gap, give the two sides separate block names.
This example assumes an existing TCP bridge named `plant`.

```yaml
version: 1
things:
  modbus:generic:plant:fan:
    bridge: modbus:tcp:plant
    config: { scanInterval: 5, maxGap: 1 }
    channels:
      speed:
        itemType: Number
        config: { address: 10, block: motor }
      demand:
        itemType: Number
        config: { address: 11, write: only, min: 0, max: 100 }
      load:
        itemType: Number
        config: { address: 12, block: drive }
items:
  FanSpeed:
    type: Number
    channel: modbus:generic:plant:fan:speed
  FanDemand:
    type: Number
    channel: modbus:generic:plant:fan:demand
  FanLoad:
    type: Number
    channel: modbus:generic:plant:fan:load
```

The two FC03 requests read one register each at 10 and 12.
Sending 60 to `FanDemand` writes the complete word 60 to 11 with FC06.
A partial write would require reading 11 first.

Each named block spans the channels selected for polling in the same table with the same poll interval, up to the protocol limit.
Named blocks ignore `maxGap`, `maxBlockRegisters` and adaptive splitting, even with `blocks: off`.
Keep every other group on one side of the gap too.
Check the Thing's `blocks` property after changing links.
Adaptive splitting learns from failed requests, so it cannot prevent the first read of a forbidden range.

### Reading a value from selected registers

Suppose register 105 holds the high word of a signed 32-bit value and register 100 holds the low word.
List the high word first.

```yaml
split-value:
  itemType: Number
  config:
    address: "105,100"
    dataType: int32
    swap: none
    skipGaps: true
```

With `skipGaps: true`, the binding reads 100 and 105 separately.
The value can change between requests.
With `skipGaps: false` (the default), it reads 100 through 105 in one request and ignores the four middle words.
In both cases the binding assembles the words in the listed order before applying `swap` and decoding the value.

Use exactly two addresses for `int32`, `uint32` or `float32` and four for `int64`, `uint64` or `float64`.
For `string` and `hex`, the list replaces `count` and can contain up to 125 words.
Address lists require holding or input registers and `write: never`, even with a separate command address.
For numeric types, `nanValue` applies to the assembled value or selected bit field.

### Binary records as hexadecimal strings

A meter may pack a status byte and a serial number into a single binary record.
For a decoder such as BIN2JSON, link the following channel to a String Item.

```yaml
record:
  itemType: String
  config: { inputType: input, address: 300, dataType: hex, count: 2, swap: none }
```

With registers `0x0001` and `0xABCD` the Item receives `0001ABCD`.
Each register contributes four uppercase hexadecimal characters, including leading zeroes.
Set `swap: none` for wire order if the Thing normally swaps bytes or words.
The usual `swap` and `nanValue` settings apply before formatting.
This read-only format requires 1 to 125 input or holding registers.

### Parts of a Register

Devices often pack several values into one register, for example status flags, or a year and a month.
`bit` and `bitLength` select one of them, on every channel type and with any integer `dataType`:

| Content                         | `bit` | `bitLength` |
|---------------------------------|-------|-------------|
| a flag in bit 3                 | 3     |             |
| an operating mode in bits 12-15 | 12    | 4           |
| the high byte                   | 8     | 8           |
| the low byte                    | 0     | 8           |

A `nanValue` that does not fit into these bits, such as `0x8000` for a single bit, is compared with the whole register, because devices usually mark a register without a value as a whole.

### Counters Split into Parts

Some devices split a large counter into neighbouring registers with a decimal factor, for example kWh from 0 to 999 in one register and MWh in the next.
`registerFactor` reads them as one value: each register counts `registerFactor` times the next one, instead of 65536 for a normal `uint32`.
`swap: word` says that the lower part comes first, as for any `uint32`:

```yaml
heat-total:
  type: number
  config: { inputType: input, address: 3501, dataType: uint32, swap: word, registerFactor: 1000, unit: kWh }
```

With 345 in register 3501 and 12 in register 3502, the channel shows 12345 kWh.
Both registers come from the same read, so the value never jumps by 1000 when the lower part rolls over.
A `nanValue` is compared with both registers together, e.g. `0x80008000`.

### Writing

A channel is writable if `write` is not `never`, and `inputType` is `holding` or `coil`, or if it has a [`commandAddress`](#different-registers-for-state-and-command).
With `on-change`, the binding reads the channel just before writing and does not write a value that the device already holds.
With `only`, the channel takes commands but never gets a state from the device.
If a command cannot be written, the item gets the last known value of the device again.
`min` and `max` protect the device from wrong values, for example a set point of 80 °C instead of 8.0 °C: a command outside them is not written, logged as a warning and counted as a write error.
They are compared after unit conversion, so `22 °C` and `71.6 °F` are both checked against a limit in `°C`; values read from the device are not limited.
`step` rounds a command to a value that the device accepts, for example `step: 0.5` turns `21.3 °C` into `21.5 °C`; rounding happens before the limits are checked.
`min`, `max` and `step` also set the range and step of sliders in the UI.

For a power limit stored in tenths of a watt with a 10 W offset, use `unit: W`, `scale: 0.1` and `offset: 10`.
A linked `Number:Power` Item can send `1.2 kW`.
The binding converts it to 1200 W before reversing the scaling, so the device receives `(1200 - 10) / 0.1 = 11900`.

```yaml
power-limit:
  itemType: Number
  itemDimension: Power
  config: { address: 100, dataType: uint16, unit: W, scale: 0.1, offset: 10, write: always, min: 10, max: 2000 }
```

Modbus can only write complete registers.
When writing part of a register, the binding reads the destination just before writing and keeps all other bits.
This requires a readable destination even with `write: only`.
If that read fails, nothing is written.
Writes of a Thing are sent one after the other, so channels that share a register can be commanded at the same time.
A change that the device or another Modbus client makes between that read and the write is lost.
When a Thing is reinitialized, pending commands are discarded and late responses cannot update the new channels.
A command already sent to the device can still take effect.
Relinking an Item keeps in-flight commands for unchanged channels.

#### Dimmer with a range of 0 to 255

A lamp stores its brightness in holding register 4700, from 0 (off) to 255 (full brightness).
Add this channel under `channels` on the Generic Thing and link it to a Dimmer Item.

```yaml
brightness:
  itemType: Dimmer
  config:
    address: 4700
    dataType: uint16
    scale: 0.39215686  # 100 / 255 converts 0–255 to 0–100%
    precision: 0
    write: always
```

On read, `scale` converts the register value to a percentage (100 divided by 255) and `precision: 0` rounds it to a whole percent.
For example, 128 reads as 50%.
On write, the binding divides the percentage by the same scale and rounds to the nearest integer.
A command of 50% writes 128, `ON` writes 255 and `OFF` writes 0.

### Delayed readback

Use delayed readback when a controller [takes several seconds to update a setpoint](https://community.openhab.org/t/165073) and the channel has no periodic poll.
This example under `channels` assumes the controller needs up to eight seconds to apply a power limit.
Replace address 100 with the register for your device.

```yaml
power-limit:
  itemType: Number
  config: { address: 100, scanInterval: 0, write: always, verify: true, verifyDelay: 8 }
```

The binding reads the linked channel at startup.
After a successful write response, it waits eight seconds and requests one fresh reading.
For example, if the previous limit was 50 and the controller applies 80 after six seconds, the default half-second read would still return 50.
With periodic polling disabled, that old reading could remain visible until a REFRESH or another write.
The eight-second read returns 80 in this example.
If the controller still reports 50, the binding publishes 50 without comparing values or retrying.

The delay leaves the write queue free.
If periodic polling is enabled, earlier polls can still publish the previous value.
When frequent polls already give timely feedback, leave `verify` disabled to avoid an extra request.
The default is 0.5 seconds.
Use 0 for immediate readback or a fractional number of seconds in millisecond steps.
No verification read is made for a skipped or failed write, a write-only channel or a raw action.

### Sending several commands from a rule

If later commands can still run when an earlier write fails, the simplest approach is to call `sendCommand` on each linked Item in turn.
For example, this JS Scripting snippet requests a light mode and then tells the controller to apply it.
Replace the example Item names with your own Number and Switch Items.

```javascript
items.getItem('LightMode').sendCommand(3);
items.getItem('ApplyLightMode').sendCommand('ON');
```

The Thing processes writes one at a time, but `sendCommand` returns without waiting for a Modbus response.
The rule sends `ON` even if the controller rejects the light mode.
Adding a delay between commands cannot confirm that the first write succeeded.

If the next write depends on the previous one succeeding, use [raw write actions](#raw-writes-from-scripts) and check each response before continuing.
The [lighting schedule example](#set-a-lighting-schedule-and-enable-it) logs the error and skips the enable command if the schedule write fails or times out.

### Raw Writes from Scripts

For devices that need a specific Modbus function or several values in one request, use the actions of the Generic Thing.
They take **zero-based protocol addresses** from 0 to 65535, regardless of `addressing`.
The last address must also fit in this range.

| Action                                     | Function | Values                                      |
|--------------------------------------------|----------|---------------------------------------------|
| `writeCoil(address, value)`                | FC05     | One boolean                                 |
| `writeHoldingRegister(address, value)`     | FC06     | One unsigned integer from 0 to 65535        |
| `writeCoils(address, values)`              | FC15     | A `boolean[]` with 1 to 1968 values         |
| `writeHoldingRegisters(address, values)`   | FC16     | An `int[]` with 1 to 123 unsigned words     |

Arrays start at the given address and occupy consecutive addresses.
A one-element array selects FC15 or FC16 even when `writeMultiple` is false.
Scalar methods always use FC05 or FC06.

**Check the device manual before using these actions.**
Raw writes can target any address, including addresses without channels and those of read-only channels.
They bypass channel limits, scaling, byte and word swaps, bit preservation and verification.
They share the Thing's unit ID, write retries, queue and write statistics with channel commands.
Scripts call these actions directly on the Thing without an Item or channel.
A successful raw write does not trigger a read or post channel states or timestamps.
Linked readable channels update on their next scheduled poll or when their Items receive a `REFRESH` command.
With `scanInterval: 0`, use `REFRESH` after the device has applied the change.

#### Wait for the response before sending another write

Each action returns a Java `CompletableFuture<AsyncModbusWriteResult>`.
If you previously checked a boolean return value, update the rule before upgrading.
Even a failed future is truthy in JavaScript.
Invalid addresses, lengths and register values still throw `IllegalArgumentException` immediately.

On success, `result.getRequest().getReference()` gives the address and `result.getResponse().getFunctionCode()` gives the response function.
The response confirms the protocol operation.
Read the device separately if the next step requires a physical state change.

An unavailable Thing or a discarded request completes the future exceptionally with `IllegalStateException`.
A transport failure preserves the original cause after the configured attempts.
For a Modbus exception response, use `getExceptionCode()` on the cause.
A timeout or disconnect can leave the outcome unknown.
Cancelling or timing out the returned future does not withdraw the write.

#### Set a lighting schedule and enable it

Suppose a lighting controller stores the start and end of its daily lighting period in holding registers 100 and 101 as minutes since midnight.
For 07:30 to 19:00, send 450 and 1140 in one FC16 request.
Enable the schedule on coil 8 only after the controller acknowledges the pair.
Use your Generic Thing UID and check the addresses against your device manual.

In openHAB 5.3 JS Scripting, awaiting a Java future directly continues before the response arrives.
Use a script timer to check completion without blocking a rule thread or calling JavaScript from a Java completion thread.
This helper checks local memory every 25 ms and sends no extra Modbus requests.

```javascript
function toPromise(future) {
  const TimeUnit = Java.type('java.util.concurrent.TimeUnit');
  future.orTimeout(10, TimeUnit.SECONDS);
  return new Promise((resolve, reject) => {
    function check() {
      if (!future.isDone()) {
        setTimeout(check, 25);
        return;
      }
      try {
        resolve(future.getNow(null));
      } catch (error) {
        reject(error.getCause?.() ?? error);
      }
    }
    check();
  });
}

async function enableSchedule() {
  const lights = actions.get('modbus', 'modbus:generic:plant:lights');
  if (!lights) throw new Error('Lighting controller unavailable');
  const schedule = Java.to([7 * 60 + 30, 19 * 60], 'int[]');
  await toPromise(lights.writeHoldingRegisters(100, schedule));
  await toPromise(lights.writeCoil(8, true));
}

enableSchedule().catch(error => {
  const code = error.getExceptionCode?.();
  console.warn(code === undefined ? String(error) : 'Modbus exception ' + code);
});
```

The example allows ten seconds per write including queueing and retries.
Adjust this for your device.
The rule returns while the sequence is pending.
Other commands and later invocations can interleave with these two writes.

#### Select the required function code

Suppose the controller also has an indicator on coil 9 and stores brightness from 0 to 100 in holding register 110.
With the same `lights` object, choose the call specified by the device manual for each operation.
Each row is an independent example.

| Operation | Single write | Multiple write with one value |
|---|---|---|
| Turn on the indicator | `lights.writeCoil(9, true)` (FC05) | `lights.writeCoils(9, Java.to([true], 'boolean[]'))` (FC15) |
| Set brightness to 60% | `lights.writeHoldingRegister(110, 60)` (FC06) | `lights.writeHoldingRegisters(110, Java.to([60], 'int[]'))` (FC16) |

#### Route roller shutter commands to two registers

The [legacy Modbus roller shutter example](https://www.openhab.org/addons/bindings/modbus/#rollershutter-example) reads the position (0–100%) from holding register 0.
The controller takes direction commands on register 1 and motion commands on register 2.
Since a channel has only one `commandAddress`, keep the position channel read-only and let a JavaScript Scripting rule choose the destination.

In `conf/yaml/rollershutter.yaml`, poll only the position once per second.
Replace the example host, port and unit ID with those of your controller.

```yaml
version: 1
things:
  modbus:tcp:shutters:
    isBridge: true
    config: { host: "127.0.0.1", port: 502, id: 1 }
  modbus:generic:shutters:livingroom:
    bridge: modbus:tcp:shutters
    config: { scanInterval: 1 }
    channels:
      position:
        itemType: Rollershutter
        config: { address: 0, inputType: holding, dataType: int16, write: never }
```

In `conf/items/rollershutter.items`, disable automatic updates so the Item shows the position reported by the controller.

```java
Rollershutter LivingRoomShutter "Living room shutter [%d %%]" { channel="modbus:generic:shutters:livingroom:position", autoupdate="false" }
```

Save the `toPromise` helper above and this rule in `conf/automation/js/rollershutter.js`.
Each recognized command queues one FC06 write.
The action takes unsigned words, so `DOWN` sends `0xffff` (65535) for the signed 16-bit value −1.
Percentage commands and other unrecognized commands cause no write.

```javascript
const commands = new Map([
  ['UP',   [1, 1]],
  ['DOWN', [1, 0xffff]],
  ['MOVE', [2, 1]],
  ['STOP', [2, 0]]
]);

rules.JSRule({
  name: 'Control the living room shutter',
  triggers: [triggers.ItemCommandTrigger('LivingRoomShutter')],
  execute: event => {
    const command = String(event.receivedCommand);
    const target = commands.get(command);
    if (!target) return;

    const [address, value] = target;
    const shutter = actions.get('modbus', 'modbus:generic:shutters:livingroom');
    if (!shutter) {
      console.warn('Shutter actions unavailable');
      return;
    }
    toPromise(shutter.writeHoldingRegister(address, value))
      .catch(error => console.warn('Shutter command ' + command + ' failed: ' + error));
  }
});
```

In Main UI, add a row of [buttons](https://www.openhab.org/docs/ui/components/oh-button.html) to a layout page.
Paste this YAML into the row's component editor to send all four commands to the same Item.

```yaml
component: f7-row
slots:
  default:
    - component: oh-button
      config: { text: Up, action: command, actionItem: LivingRoomShutter, actionCommand: UP }
    - component: oh-button
      config: { text: Stop, action: command, actionItem: LivingRoomShutter, actionCommand: STOP }
    - component: oh-button
      config: { text: Down, action: command, actionItem: LivingRoomShutter, actionCommand: DOWN }
    - component: oh-button
      config: { text: Move, action: command, actionItem: LivingRoomShutter, actionCommand: MOVE }
```

### Waiting for a slow device to apply a command

Some [inverters](https://community.openhab.org/t/165073) return the previous setpoint for several seconds after acknowledging a write.
The example uses a placeholder address for a controller polled every two seconds.

```yaml
power-limit:
  itemType: Number
  config: { address: 100, scanInterval: 2, write: on-change, writeSettleTime: 10 }
```

Suppose the device last reported 50 and you command 80.
Repeated readings of 50 could undo the Item’s predicted state while the device is still applying the change.
The binding holds those readings back.
If the device reports 60, the binding publishes 60 immediately and ends the wait, even though the target was 80.
Subsequent readings, including a return to 50, follow normal polling rules.

The comparison uses the last decoded channel value before the command.
Changes to unrelated bits in a shared register do not count as a change.

```text
On a read while settling:
    If the previous state is unknown or the reading is invalid:
        Publish the reading and stop settling
    If the reading matches the command:
        Publish the reading and stop settling
    If the reading differs from the previous state:
        Publish the reading and stop settling
    If the settling time has expired:
        Publish the reading and stop settling
    Otherwise:
        Suppress the repeated reading
```

A poll can overtake a queued write, so the same check applies for up to ten seconds while the command is queued or in flight.
If the wait is still active when the write succeeds, a fresh ten-second window starts.
At expiry the binding requests a fresh reading, even with `scanInterval: 0`.
It never retries the command as part of settling.
Periodic reads, verification and REFRESH all use this check.
Polling, read timestamps and other channels continue normally.
The binding does not predict the new state, so what you see while waiting depends on Item autoupdate.

A new command supersedes the previous wait.
A failed or skipped write ends its wait.
Raw actions and write-only channels do not start a wait.
The default is 0 (disabled).
Use fractional seconds in millisecond steps if needed.

### Options

Devices often code a mode or state as a number.
`options` names these numbers, separated by commas, as `value=label`:

```yaml
operating-mode:
  type: number
  config: { address: 1500, dataType: uint16, write: on-change, options: "1=Standby,3=Comfort,4=Eco,5=DHW" }
```

- The state stays the number; the UI shows the labels, e.g. in a list to pick from.
- Rules should compare the number, not the label: labels are display text and may be changed or translated.
- Commands may only write one of the values, as a number.
- Values are compared after `scale` and `offset`. Use options only on channels without `unit`, because the UI compares the labels with the state as text.

### Different Registers for State and Command

Some devices report a state in one register and take commands in another one.
`commandAddress` writes the commands there, while `address` is read for the state:

```java
Type switch : relay "Relay" [ address=14240, bit=0, commandAddress=14241, commandOn=2, commandOff=1, write="on-change", verify=true ]
```

`commandType: auto` selects `holding` for `holding` and `input`, or `coil` for `coil` and `discrete_input`.
Set `commandAddress` whenever the state and command use different tables, even if their addresses have the same number.

#### Read a relay status bit and write a coil

Suppose a controller reports the relay state in bit 3 of holding register 100 but takes commands on coil 200.
Add this channel under the Generic Thing's `channels` and link it to a Switch Item.
The examples use zero-based addresses and the default `writeMultiple: false`.

```yaml
relay:
  type: switch
  config: { address: 100, bit: 3, commandType: coil, commandAddress: 200, write: always }
```

A value of `0x0008` in register 100 shows the relay as `ON`.
Sending `OFF` writes `false` to coil 200 using FC05.
The next poll reads register 100 to report the actual state.

#### Change a fan speed without disturbing other settings

On a different controller, the fan reports its speed in bits 3 and 4 of holding register 100.
Commands select the speed in bits 6 and 7 of holding register 200.
Use `commandBit` and optionally `commandBitLength` with an integer `dataType` and no `registerFactor`.

```yaml
fan-speed:
  type: number
  config:
    address: 100
    bit: 3
    bitLength: 2
    commandAddress: 200
    commandBit: 6
    commandBitLength: 2
    options: "0=Off,1=Low,2=Medium,3=High"
    write: on-change
```

Send the number `2` to the linked Number Item to select Medium.
If register 100 already reports Medium, the binding skips the command.
If it reports Low, the binding reads register 200 and replaces just the two speed bits.
For example, `0xA57F` becomes `0xA5BF` in the FC06 request.
If the destination read fails, nothing is written.

#### Command mapping rules

- Without `commandBit`, writing to the same holding register keeps the state field, including the byte selected by `int8` or `uint8`.
  **Upgrade note:** Earlier versions overwrote the whole register when `commandAddress` repeated `address`.
  This configuration now preserves the other bits and requires a readable register.
- At a different destination, omitting `commandBit` writes the whole value without reading the destination.
  Multi-register values must use identical or disjoint ranges within one table.
- `dataType`, `swap`, `scale`, `offset`, `step`, limits and `options` apply to both state and command.
  A coil takes a single boolean value.
- With `commandAddress` or `commandBit`, `commandOn` and `commandOff` are only written.
  The state is `ON` for every value but 0, or for `stateOn`.
- `on-change` checks the state first.
  If it already shows the command, both the write and any separate destination read are skipped.
- `verify` reads the state after the write, so the item shows whether the device took the command.

### Transformations

Scaling, units and values for `ON` and `OFF` are parameters of the channel.
A [transformation profile](https://www.openhab.org/docs/configuration/transformations.html) can process the value on an individual Item link.
For a calculation shared by all links, use `readTransform` on a read-only `hex` channel.
The chain receives uppercase hex. Only a String channel can omit the chain and publish the hex directly.

| Item type | Result to return |
|---|---|
| String | Text |
| Number | A bare number. The binding applies scaling and attaches the configured unit. |
| Switch | `ON` or `OFF` |
| Contact | `OPEN` or `CLOSED` |
| Dimmer, Rollershutter | A bare number that gives 0 to 100 after scaling. Omit the percent sign. |

Return `UNDEF` when the record is unusable.
A missing result, an invalid state or an out-of-range percentage also produces `UNDEF`.

#### Tank getting full

A tank controller reports the current volume in holding register 300 and the capacity in 301.
Both are signed 16-bit integers in litres.
Turn on a warning at 90% capacity using both values from the same read.
This example assumes an existing TCP bridge named `plant` and the Binary to JSON and JavaScript Scripting add-ons.

```yaml
version: 1
things:
  modbus:generic:plant:tank:
    bridge: modbus:tcp:plant
    channels:
      nearlyFull:
        itemType: Switch
        config:
          address: 300
          dataType: hex
          count: 2
          swap: none
          readTransform: >-
            BIN2JSON:short volume; short capacity;  ∩  JS:|((v) =>
            v.capacity <= 0 || v.volume < 0 || v.volume > v.capacity ? 'UNDEF' :
            v.volume >= 0.9 * v.capacity ? 'ON' : 'OFF')(JSON.parse(input))
items:
  TankNearlyFull:
    type: Switch
    channel: modbus:generic:plant:tank:nearlyFull
```

For a 1,000 litre tank, the Switch reads `OFF` at 899 litres and `ON` at 900 litres.
A missing or invalid capacity must not clear the warning as if the tank were empty.
The script returns `UNDEF` for a nonpositive capacity or a volume outside the tank's range.

#### SunSpec phase A power

A SunSpec integer meter stores phase A watts at model offset 19 and the shared power exponent at offset 22.
See the [openHAB SunSpec meter parser](https://github.com/openhab/openhab-addons/blob/5.3.0/bundles/org.openhab.binding.modbus.sunspec/src/main/java/org/openhab/binding/modbus/sunspec/internal/parser/MeterModelParser.java).
This example assumes the model ID is at protocol address 40069 and `addressing: 0`.
Adjust both addresses to your meter and install Binary to JSON and JavaScript Scripting.
Add this channel under `channels`.

```yaml
phase-a-power:
  itemType: Number
  itemDimension: Power
  config:
    address: "40088,40091"
    dataType: hex
    swap: none
    nanValue: "0x8000"
    readTransform: >-
      BIN2JSON:short watts; short sf;  ∩  JS:|((v) => v.watts * 10 ** v.sf)(JSON.parse(input))
    unit: W
```

The poller reads 40088 through 40091 together, so all four registers must be readable.
Only the two listed words enter the chain, in the order given.
The list replaces `count` and by default must fit within 125 consecutive registers.
Swaps apply to the selected record as a whole.
If either selected word is `0x8000`, the channel reports `UNDEF` before running the transformation.

For example, `4650FFFF` decodes to 18000 and −1.
The script calculates 18000 × 10⁻¹ and the channel publishes 1800 W.
A linked `Number:Power` Item with `unit="kW"` receives 1.8 kW.

#### Reading measurements and status without polling the gap

The [NIVUS Modbus TCP/RTU register map](https://www.nivus.com/en-uk/services/downloadcenter?cHash=28dc02f0cb8fe67ff4d0a26da176c6b9&tx_avnivus_download%5Baction%5D=download&tx_avnivus_download%5Bcontroller%5D=Download&tx_avnivus_download%5Bdownload%5D=2104#page=19) gives the first measurement point five scaled readings and a shared status register.
A set bit marks the corresponding reading invalid.
The example keeps the raw register words because scaling depends on the device configuration.
It requires Binary to JSON and JavaScript Scripting.

With `addressing: 0` and the default block size, the channel reads input registers 0–4 in one request and register 90 in a second request.
It never requests registers 5–89.
A device may change between the two requests.
Keep `skipGaps` off when the calculation requires one Modbus response.

```yaml
measurements:
  itemType: String
  config:
    inputType: input
    address: "0,1,2,3,4,90"
    skipGaps: true
    dataType: hex
    swap: none
    readTransform: >-
      BIN2JSON:ushort flow; ushort level; ushort velocity;
      ushort water; ushort air; ushort status;  ∩  JS:|((v) => {
        const reading = (raw, mask) => ({raw, valid: (v.status & mask) === 0});
        return JSON.stringify({
          flow: reading(v.flow, 1),
          level: reading(v.level, 2),
          velocity: reading(v.velocity, 4),
          water: reading(v.water, 8),
          air: reading(v.air, 16)
        });
      })(JSON.parse(input))
```

With `skipGaps: true`, the channel has its own poll and cannot join a named block.
The binding reads up to 125 selected words in ascending address order, splitting long runs at `maxBlockRegisters`.
It restores the configured order before transforming the record.
Other channels retain their own polling settings.
Set the interval long enough for every request to finish, including retries.
A newer first response supersedes any incomplete sample.

The Thing's `maxTries` applies to each request.
If a request fails after retries or returns a short response, the binding discards the entire partial sample and records a read error.
With the default `errorPolicy: undef`, a failed multi-request sample immediately publishes `UNDEF`.
With `errorPolicy: keepLast`, the previous complete record stays visible and can become stale.
The next poll starts over at the first range.
The binding never fills missing words from a previous sample or retries by reading through a gap.
A successful read with status `0x000A` produces a complete JSON record with `valid: false` for level and water temperature only.

#### Calculating house power from a Huawei SUN2000 inverter and grid meter

This example assumes one inverter and a grid meter accessible through the same Modbus unit.
With `addressing: 0`, the channel reads three ranges from the [SUN2000 register map](https://www.photovoltaikforum.com/core/file-download/279936/#page=53).
Addresses 32080–32081 give inverter active power in watts, 37100 gives meter status and 37113–37114 give grid active power in watts.
The span of 5,035 registers exceeds the [FC03 limit of 125](https://www.modbus.org/file/secure/modbusprotocolspecification.pdf#page=15), so this channel requires `skipGaps: true`.

```yaml
house-power:
  itemType: Number
  itemDimension: Power
  config:
    inputType: holding
    address: "32080,32081,37100,37113,37114"
    skipGaps: true
    dataType: hex
    swap: none
    readTransform: >-
      BIN2JSON:int inverter; ushort status; int grid;  ∩  JS:|((v) =>
      v.status === 1 && [v.inverter, v.grid].every(w => w > -0x80000000 && w < 0x7FFFFFFF)
      ? v.inverter - v.grid : "UNDEF")(JSON.parse(input))
    unit: W
```

Link the channel to a `Number:Power` Item.
Grid power is positive for export and negative for import.
For example, generating 3500 W and exporting 1200 W gives a house load of 2300 W.
The readings come from separate requests, so rapid changes can briefly skew the result.

The script returns `UNDEF` unless the meter reports normal operation (1) and both readings pass the range check.
It rejects the [Huawei Solar library's invalid signed 32-bit value](https://github.com/wlcrs/huawei-solar-lib/blob/v3.2.4/src/huawei_solar/register_definitions/number.py#L154-L159) (`0x7FFFFFFF`) and also excludes the signed minimum (`-0x80000000`) as a precaution.

### Timestamps

A `timestamp` channel shows when something happened to another channel of the Thing.
The other channel is polled for `read-success` and `read-error`, even if it is not linked.

| Parameter | Type | Default      | Description                                                   |
|-----------|------|--------------|---------------------------------------------------------------|
| `channel` | text |              | ID of the other channel (required).                           |
| `event`   | text | read-success | `read-success`, `read-error`, `write-success`, `write-error`. |

### Device Templates

A template for a device family can check that it fits the device at hand.
`expect` lists the values of a channel that a fitting device shows, e.g. the model or controller id, and `expectAvailable` marks channels that a fitting device always fills.
If a value does not fit, the Thing stays `ONLINE`, its status shows which channel did not fit, and a warning is logged:

```yaml
sg-ready-controller-identification:
  type: number
  config: { inputType: input, address: 5001, dataType: uint16, expect: "390,391,449" }
outdoor-temperature:
  type: number
  config: { inputType: input, address: 506, dataType: int16, scale: 0.1, unit: "°C", nanValue: "0x8000", expectAvailable: true }
```

Templates for several devices are in the [project repository](https://github.com/robd3/openhab-modbus-generic/tree/main/templates); [Writing a Device Template](https://github.com/robd3/openhab-modbus-generic/blob/main/docs/writing-templates.md) explains how to make one, and a [JSON schema](https://github.com/robd3/openhab-modbus-generic/blob/main/schema/template.schema.json) lets editors check it.
A configuration of the Home Assistant Modbus integration can be converted into a template with [Porting a Home Assistant Modbus Configuration](https://github.com/robd3/openhab-modbus-generic/blob/main/docs/home-assistant-modbus.md).

### Statistics

Every new Thing has these channels, they are updated once a minute.
The numbers count from the start of the Thing.

| Channel          | Item type | Description                                                                       |
|------------------|-----------|-----------------------------------------------------------------------------------|
| `reads`          | Number    | Successful read requests.                                                         |
| `read-errors`    | Number    | Failed read requests.                                                             |
| `writes`         | Number    | Successful write requests.                                                        |
| `writes-skipped` | Number    | Writes that were not sent because the device already held the value.              |
| `write-errors`   | Number    | Commands that could not be written.                                               |
| `block-errors`   | String    | Failed and total requests with the last error of each read block that has failed. |

The Thing properties `blocks`, `requestsPerMinute` and `splitPoints` show how the channels were grouped into read requests.

### When the Thing Goes OFFLINE

After 3 failed reads in a row, of any blocks and without an answer in between, the binding reads the smallest block that answered before.
If that fails too, the Thing goes `OFFLINE` at once, without waiting for blocks that are read rarely.
If it answers, only some blocks fail and the Thing stays `ONLINE` with a description of how many.
Blocks that never answered do not count once another block has answered, because some devices stay silent for registers they do not have.
The first answer brings the Thing back `ONLINE`, and blocks that were not read in between are read at once.

All Things on one bridge share the bus, and requests run one after another.
When the whole bus is down, every request waits for the timeout `maxTries` times, so the Things slow each other down and take longer to go `OFFLINE`.
Blocks of registers a device does not answer have the same effect while the bus works.
With `maxTries=1` the Things notice a dead bus about twice as fast; use it when the bus is reliable.
Set `writeMaxTries=3` as well, otherwise commands are sent only once too.

## Full Example

### Thing File

```java
Bridge modbus:tcp:battery "Battery" [ host="192.168.1.50", port=502, id=1 ] {
    Thing generic device "Battery Registers" [ scanInterval=30, maxGap=4 ] {
        Channels:
            Type number : soc "SOC" [ address=32104, dataType="uint16", unit="%" ]
            Type number : power "Battery Power" [ address=32202, dataType="int32", unit="W", scanInterval=10 ]
            Type number : internal-temperature "Temperature" [ address=35000, dataType="int16", scale=0.1, unit="°C" ]
            Type switch : schedule-enable "Schedule Enable" [ address=43104, dataType="uint16", write="on-change" ]
            Type string : device-name "Device Name" [ address=31000, dataType="string", count=10 ]
    }
}
```

### YAML File

The same device, with the standard `itemType` and `itemDimension` of openHAB instead of a channel type.
`itemDimension` must fit `unit`.
For a battery charge of 50%, use `Number` with `itemDimension: Dimensionless` and `unit: "%"`.
A lamp brightness of 50% uses `itemType: Dimmer` and a shade position uses `itemType: Rollershutter`.
Both controls take values from 0 to 100 without a configured unit.

```yaml
version: 1
things:
  modbus:tcp:battery:
    isBridge: true
    label: Battery
    config:
      host: 192.168.1.50
      port: 502
      id: 1
  modbus:generic:battery:device:
    bridge: modbus:tcp:battery
    label: Battery Registers
    config:
      scanInterval: 30
      maxGap: 4
    channels:
      soc:
        itemType: Number
        itemDimension: Dimensionless
        config: { address: 32104, dataType: uint16, unit: "%" }
      power:
        itemType: Number
        itemDimension: Power
        config: { address: 32202, dataType: int32, unit: W, scanInterval: 10 }
      schedule-enable:
        itemType: Switch
        config: { address: 43104, dataType: uint16, write: on-change }
```

### Item File

```java
Number:Dimensionless Battery_SOC   "SOC [%d %%]"   { channel="modbus:generic:battery:device:soc" }
Number:Power         Battery_Power "Power [%d W]"  { channel="modbus:generic:battery:device:power" }
Switch               Battery_Sched "Schedule"      { channel="modbus:generic:battery:device:schedule-enable" }
```
