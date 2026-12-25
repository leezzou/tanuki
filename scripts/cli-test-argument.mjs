import {gzipSync} from 'node:zlib';
import assert from 'node:assert/strict';

// 与 Android 本机桥一致。整段程序只压缩一次，连同测试替身一起校验启动参数大小。
export function bridgeArgument(source) {
  const packed=gzipSync(source).toString('base64');
  const program="new Function('require','module',require('node:zlib').gunzipSync(Buffer.from('"+
    packed+"','base64'),{maxOutputLength:"+Buffer.byteLength(source)+"}).toString('utf8'))(require,module);";
  assert.ok(Buffer.byteLength(program)<125000,'本机桥超过单参数长度限制');
  return program;
}
