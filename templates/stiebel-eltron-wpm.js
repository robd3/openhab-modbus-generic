// Stiebel Eltron WPM with the Modbus Generic Binding: what the binding does not do by itself.
// Copy to conf/automation/js/. Item names follow templates/stiebel-eltron-wpm.yaml with prefix WPgen_.
const P = 'WPgen_';
const TOTALS = ['production_heat_total', 'production_water_total', 'production_nhz_heat_total',
  'production_nhz_water_total', 'consumption_heat_total', 'consumption_water_total'];

function num(name) {
  const s = items.getItem(name).state;
  return (s === 'NULL' || s === 'UNDEF') ? null : parseFloat(s);
}

// Energy totals: the device holds kWh (0..999) and MWh in two registers.
function updateTotal(t) {
  const kwh = num(P + t + '_kwh');
  const mwh = items.getItem(P + t + '_mwh').quantityState;
  if (kwh === null || mwh === null) return;
  items.getItem(P + t).postUpdate((mwh.toUnit('kWh').float + kwh).toFixed(0) + ' kWh');
}
rules.JSRule({
  name: 'Stiebel Eltron (generic): energy totals',
  triggers: TOTALS.flatMap(t => [triggers.ItemStateUpdateTrigger(P + t + '_kwh'), triggers.ItemStateUpdateTrigger(P + t + '_mwh')]),
  execute: (event) => updateTotal(event.itemName.slice(P.length).replace(/_(kwh|mwh)$/, '')),
  id: 'stiebel-generic-energy-totals'
});

// SG Ready: show the operating state 1..4 from the two input lines, 0 = SG Ready off, -1 = no lines.
function inputLines() {
  const on = num(P + 'sg_ready_on_off_switch');
  const in1 = num(P + 'sg_ready_input1');
  const in2 = num(P + 'sg_ready_input2');
  if (in1 === null && in2 === null) return -1;
  if (on === 0) return 0;
  if (in1 === 0 && in2 === 1) return 1;
  if (in1 === 0 && in2 === 0) return 2;
  if (in1 === 1 && in2 === 0) return 3;
  if (in1 === 1 && in2 === 1) return 4;
  return -1;
}
rules.JSRule({
  name: 'Stiebel Eltron (generic): SG Ready state',
  triggers: ['sg_ready_on_off_switch', 'sg_ready_input1', 'sg_ready_input2'].map(n => triggers.ItemStateUpdateTrigger(P + n)),
  execute: () => items.getItem(P + 'sg_ready_input_lines').postUpdate(inputLines()),
  id: 'stiebel-generic-sg-ready-state'
});

// SG Ready: a command 1..4 on the combined item sets the two input lines.
rules.JSRule({
  name: 'Stiebel Eltron (generic): SG Ready command',
  triggers: [triggers.ItemCommandTrigger(P + 'sg_ready_input_lines')],
  execute: (event) => {
    const state = parseInt(event.receivedCommand);
    if (!(state >= 1 && state <= 4)) {
      console.warn('SG Ready: only 1 to 4 can be set, got ' + event.receivedCommand);
      return;
    }
    items.getItem(P + 'sg_ready_input1').sendCommand(state < 3 ? 0 : 1);
    items.getItem(P + 'sg_ready_input2').sendCommand(state === 2 || state === 3 ? 0 : 1);
  },
  id: 'stiebel-generic-sg-ready-command'
});

// The binding posts unchanged values only every few minutes, so calculate once at start.
TOTALS.forEach(updateTotal);
items.getItem(P + 'sg_ready_input_lines').postUpdate(inputLines());
