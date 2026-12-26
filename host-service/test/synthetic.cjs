// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// 只供回环测试使用，不访问外部模型。
const fs = require('node:fs');
const path = require('node:path');

function configureCodex(f, api) {
    fs.writeFileSync(path.join(f.home, '.codex', 'config.toml'), [
      'cli_auth_credentials_store = "file"', 'mcp_oauth_credentials_store = "file"',
      'features.enable_request_compression = false',
      'model = "gpt-5.4"', 'model_provider = "douya_fixture"', 'project_doc_max_bytes = 0',
      '[model_providers.douya_fixture]', 'name = "Local Fixture"', 'wire_api = "responses"',
      'base_url = ' + JSON.stringify(api), 'request_max_retries = 0', 'stream_max_retries = 0', '',
    ].join('\n'));
}

function responseStream(res, index, text, request) {
  const response = { id: 'resp_' + index, model: 'gpt-5.4', status: 'in_progress', object: 'response',
    created_at: Math.floor(Date.now() / 1000), output: [] };
  const item = { id: 'msg_' + index, type: 'message', role: 'assistant', content: [] };
  const part = { type: 'output_text', annotations: [], text: '' };
  let seq = 0;
  function write(type, fields) {
    res.write('event: ' + type + '\ndata: ' + JSON.stringify({ type, sequence_number: seq++, ...fields }) + '\n\n');
  }
  write('response.created', { response });
  if (request) {
    const call = { type: 'function_call', id: 'fc_test', call_id: 'call_test',
      namespace: 'permissions', name: 'request_permissions', arguments: '' };
    write('response.output_item.added', { item: call, output_index: 0 });
    call.arguments = JSON.stringify({ permissions: { file_system: { write: [request] } }, reason: 'synthetic fixture' });
    write('response.function_call_arguments.delta', { output_index: 0, item_id: call.id, delta: call.arguments });
    write('response.function_call_arguments.done', { output_index: 0, item_id: call.id, arguments: call.arguments });
    write('response.output_item.done', { output_index: 0, item: call });
    write('response.completed', { response: { ...response, status: 'completed', output: [call] } });
    res.end();
    return;
  }
  write('response.output_item.added', { item, output_index: 0 });
  const slot = { item_id: item.id, output_index: 0, content_index: 0 };
  write('response.content_part.added', { ...slot, part });
  write('response.output_text.delta', { ...slot, delta: text });
  write('response.output_text.done', { ...slot, text });
  part.text = text;
  write('response.content_part.done', { ...slot, part });
  item.content.push(part);
  write('response.output_item.done', { item, output_index: 0 });
  write('response.completed', { response: { ...response, status: 'completed', output: [item],
    usage: { input_tokens: 20, output_tokens: 5, total_tokens: 25 } } });
  res.end();
}

module.exports = {configureCodex,responseStream};
