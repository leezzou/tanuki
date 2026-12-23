import assert from 'node:assert/strict';
import {parseAction} from '../app/src/main/assets/device/phone-control.mjs';

assert.equal(parseAction(['screen']), 'screen');
assert.equal(parseAction(['click', 'abcdabcd12341234']), 'click abcdabcd12341234');
for (const args of [[], ['shell'], ['screen', 'more'], ['input', 'x'], ['click', '1', '1'],
                    ['click', 'abcdabcd12341234\nscreen'], ['open', 'url']]) {
  assert.throws(() => parseAction(args), /invalid_request/);
}
console.log('手机协助客户端：2 项正常、7 项拒绝检查通过');
