import assert from 'node:assert/strict';
import { test } from 'node:test';
import { FilterTypes, isFilterValue } from '../src/plugins/types/filterTypes.ts';

test('plugin filter payloads retain their declared kind and wire value shape', () => {
  for (const [kind, wireType, valid, invalid] of [
    [FilterTypes.TextInput, 'Text', '', 0],
    [FilterTypes.Picker, 'Picker', 'fantasy', ['fantasy']],
    [FilterTypes.Switch, 'Switch', false, 'false'],
    [FilterTypes.CheckboxGroup, 'Checkbox', ['fantasy'], 'fantasy'],
    [FilterTypes.MultiText, 'MultiText', ['a', 'b'], 'a,b'],
    [FilterTypes.ExcludableCheckboxGroup, 'XCheckbox', { exclude: ['fantasy'] }, []],
  ]) {
    assert.equal(isFilterValue({ type: wireType, value: valid }, kind), true, wireType);
    assert.equal(isFilterValue({ type: wireType, value: invalid }, kind), false, wireType);
  }
  assert.equal(isFilterValue({ type: 'Picker', value: 'fantasy' }, FilterTypes.TextInput), false);
  assert.equal(isFilterValue({ type: 'XCheckbox', value: null }, FilterTypes.ExcludableCheckboxGroup), false);
});
