// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// 官方进程协议。只接受会话服务已经核验的授权、工作目录和本机记录的原生编号。
const fs = require('node:fs');
const path = require('node:path');
const { randomUUID } = require('node:crypto');
const { isDeepStrictEqual } = require('node:util');

function check(value, code = 'unsupported') {
  if (!value) throw Object.assign(new Error(code), { code });
}
const record = value => !!value && typeof value === 'object' && !Array.isArray(value);
const tag = value => typeof value === 'string' && /^[\w.-]{1,160}$/.test(value);
const uuid = value => typeof value === 'string' &&
  /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/i.test(value);

// 单帧有上限，仍不能让大量并行待确认工具累积无界的补丁或参数。
function countInput(turn, input) {
  turn.inputBytes = (turn.inputBytes || 0) + Buffer.byteLength(JSON.stringify(input));
  check(turn.inputBytes <= 4 * 1024 * 1024, 'capacity');
}

// 工具目标至少与 files.cjs 一样严格，不将模型给出的命令、补丁正文或绝对路径发到手机。
const reserved = /^(?:con|prn|aux|nul|com[0-9]|lpt[0-9])(?: *\.|$)/i;
const sensitive = /(?:^|[ ._@+-])(?:accounts?|creds?|credentials?|cookies?|id_(?:rsa|dsa|ed\d+|ecdsa)|private|(?:api|access|secret|signing|private)[ ._-]?keys?|secrets?|tokens?|passwords?|passwds?|keystores?|keychains?|(?:access|refresh|id)tokens?|vaults?|oauth\w*|auth|ssh|gpg|gnupg|aws|gcloud|service[ ._-]?accounts?|google-services|googleservice-info|adminsdk\w*)(?:$|[ ._@+-])/i;
const privateFile = /\.(?:pem|pfx|p12|key|keystore|jks|asc|kdbx?|gpg|db|db3|sqlite\d?|env|p8|der|ovpn|ppk|p7b|cer|crt|keychain-db|lnk|url|scf)(?:$|[._-])/i;
const known = new Set(['gradle.properties', 'local.properties', 'netrc', 'npmrc', 'pypirc', 'gitconfig',
  'authorized_keys', 'authorized_keys2', 'known_hosts', 'sshd_config', 'kubeconfig', 'login data', 'web data',
  'appdata', 'system32', 'programdata', 'windows', 'library', 'keychains', 'autorun.inf', 'desktop.ini']);
function visible(name) {
  return name && name === name.trim() && name === name.normalize('NFKC') && Buffer.byteLength(name) <= 150 &&
    !name.startsWith('.') && !name.endsWith('.') && /^[\p{L}\p{M}\p{N} ._+@,()\[\]-]+$/u.test(name) &&
    !reserved.test(name) && !known.has(name.toLowerCase()) && !sensitive.test(name) && !privateFile.test(name);
}
function target(spec, helpers, name, write) {
  if (!spec.permissions.has(write ? 'files.write' : 'files.read') ||
      typeof name !== 'string' || !name || name.length > 8192) return;
  const cwd = spec.cwd;
  const normalized = process.platform === 'win32' ? name.replaceAll('/', '\\') : name;
  if (/^[\\/]{2}/.test(normalized) || normalized.split(path.sep).some(v => v === '..' || v === '.')) return;
  const absolute = path.resolve(cwd, normalized);
  const relative = path.relative(cwd, absolute);
  const parts = relative.split(path.sep);
  if (!relative || parts.length > 24 || !parts.every(visible) ||
      (normalized !== relative && normalized !== absolute)) return;
  try {
    if (helpers.workspaceIdentity(cwd) !== spec.identity) return;
    if (helpers.projectFile(cwd, absolute) !== parts.join('/')) return;
    const identity = helpers.fileIdentity(absolute);
    if (identity === undefined || (!identity && !write) || (identity && !spec.permissions.has('files.read'))) return;
    if (identity && fs.lstatSync(absolute).size > 4 * 1024 * 1024) return;
    const parent = helpers.workspaceIdentity(path.dirname(absolute));
    return { path: parts.join('/'), absolute, write, identity, parent, action: write ? identity ? 'update' : 'add' : 'read' };
  } catch { /* 不把文件系统异常、路径或原始参数交给模型。 */ }
}
function sameTarget(spec, helpers, file) {
  return isDeepStrictEqual(file, target(spec, helpers, file.absolute, file.write));
}
const title = file => file.write ? file.identity ? '允许本次修改文件？' : '允许本次新建文件？' : '允许本次读取文件？';

// 官方最低优先级默认层。只在电脑没有已有默认层时提供，保留管理员、用户和项目的拒绝规则。
// 原生 safe-mode / bare 会忽略用户 deny；直接加 --approval-mode 也会覆盖更严格的 plan。
function qwenPolicy(cwd, regular) {
  check(!process.env.QWEN_CODE_SYSTEM_DEFAULTS_PATH && !process.env.QWEN_CODE_SYSTEM_SETTINGS_PATH &&
    !process.env.QWEN_CODE_HOME && !process.env.QWEN_HOME,
    'unavailable');
  const dir = process.platform === 'darwin' ? '/Library/Application Support/QwenCode' :
    process.platform === 'win32' ? 'C:\\ProgramData\\qwen-code' : '/etc/qwen-code';
  const file = path.join(__dirname, 'qwen-approval.json');
  // 标明当前格式，防止 CLI 把这个固定的只读文件当作旧版设置迁移。
  const policy = { $version: 4, tools: { approvalMode: 'default' },
    memory: { enableManagedAutoMemory: false, enableManagedAutoDream: false },
    general: { enableAutoUpdate: false },
    permissions: { ask: ['Read', 'read_file', 'Write', 'write_file', 'Edit', 'edit'] } };
  try {
    check(!fs.lstatSync(path.join(dir, 'system-defaults.json'), { throwIfNoEntry: false }));
    const st = regular(file, cwd);
    check(st.size <= 4096n && st.nlink === 1n);
    check(isDeepStrictEqual(JSON.parse(fs.readFileSync(file, 'utf8')), policy));
    return file;
  } catch { check(false, 'unavailable'); }
}
const qwenExclude = [
  'web_fetch', 'get_goal', 'update_goal', 'tool_call', 'tool_search', 'skill',
  'grep_search', 'glob', 'notebook_edit', 'run_shell_command', 'report_findings',
  'ask_user_question', 'enter_worktree', 'exit_worktree', 'cron_create', 'cron_list',
  'cron_delete', 'loop_wakeup', 'monitor', 'read_mcp_resource', 'prune_tool_result',
  'agent', 'list_agents', 'task_stop', 'send_message', 'manage_memory', 'search_memory',
  'zoom_image', 'web_search', 'list_directory', 'read_many_files', 'todo_write',
];
const qwenFields = new Map([
  ['read_file', ['file_path', 'offset', 'limit', 'pages']],
  ['write_file', ['file_path', 'content', 'record_as_artifact']],
  ['edit', ['file_path', 'old_string', 'new_string', 'replace_all', 'record_as_artifact']],
]);
function qwenFile(spec, helpers, tool, input) {
  if (!record(input) || !qwenFields.has(tool) ||
      Object.keys(input).some(key => !qwenFields.get(tool).includes(key))) return;
  if (input.record_as_artifact !== undefined && input.record_as_artifact !== false) return;
  if (tool === 'edit' && (typeof input.old_string !== 'string' || typeof input.new_string !== 'string' ||
      (input.replace_all !== undefined && typeof input.replace_all !== 'boolean'))) return;
  if (tool === 'write_file' && typeof input.content !== 'string') return;
  if (tool === 'read_file' && ((input.pages !== undefined && typeof input.pages !== 'string') ||
      [input.offset, input.limit].some(v => v !== undefined && (!Number.isSafeInteger(v) || v < 0)))) return;
  return target(spec, helpers, input.file_path, tool !== 'read_file');
}

function qwen(agent, helpers) {
  const { spec } = agent;
  check(!agent.native || uuid(agent.native), 'stale');
  function deadline(turn, ms) {
    clearTimeout(turn.timer);
    turn.timer = setTimeout(() => agent.finish(turn, 'error', { code: 'unavailable' })
      .catch(() => agent.close()), ms);
    turn.timer.unref();
  }
  function control(turn, request) {
    turn.request = randomUUID();
    agent.write({ type: 'control_request', request_id: turn.request, request });
  }
  function start(turn) {
    // 官方 SDK 文本也会先展开 @文件，不经过工具确认。拒绝本机指令，不代替用户改写问题。
    if (/(?<!\\)@|^\s*[!/]/u.test(turn.text)) {
      return agent.publish(turn, 'progress', { label: 'Qwen Code 不接受本机指令或文件引用。输入普通 @ 请写成 \\@。' })
        .then(() => agent.finish(turn, 'error', { code: 'unsupported' }));
    }
    const id = turn.expected = agent.native || randomUUID();
    const exclude = [...qwenExclude];
    if (!spec.permissions.has('files.read')) exclude.push('read_file');
    if (!spec.permissions.has('files.write')) exclude.push('write_file', 'edit');
    turn.message = 0;
    turn.calls = new Map();
    turn.decisions = new Set();
    turn.phase = 'initialize';
    spec.env.QWEN_CODE_SYSTEM_DEFAULTS_PATH = qwenPolicy(spec.cwd, helpers.regular);
    spec.env.QWEN_DISABLE_AUTO_TITLE = '1';
    // 不从用户配置添加扩展或 MCP。白名单使用本次随机空名称空间，不接受手机参数。
    agent.start(['--input-format', 'stream-json', '--output-format', 'stream-json',
      '--include-partial-messages', '--extensions', randomUUID(), '--allowed-mcp-server-names', randomUUID(),
      '--exclude-tools', ...exclude, '--max-tool-calls', '64',
      agent.native ? '--resume' : '--session-id', id]);
    deadline(turn, 35_000);
    control(turn, { subtype: 'initialize', timeout: { canUseTool: 180_000 } });
  }
  async function handshake(turn, frame) {
    const response = frame.response;
    check(frame.type === 'control_response' && response?.request_id === turn.request &&
      response.subtype === 'success', 'unavailable');
    const result = response.response;
    if (turn.phase === 'initialize') {
      check(result?.session_id === turn.expected, 'stale');
      check(result.subtype === 'initialize' && result.capabilities?.can_handle_can_use_tool === true);
      // 该控制请求只查询权限判断，不调用工具。只有默认模式返回明确的“须人工批准”。
      turn.phase = 'permission';
      control(turn, { subtype: 'can_use_tool', tool_name: 'read_file', input: {} });
      return;
    }
    if (result?.subtype !== 'can_use_tool' || result.behavior !== 'deny' ||
        result.message !== 'Tool execution requires manual approval. Update permission mode or approve via host.') {
      await agent.publish(turn, 'progress', { label: '请先在电脑将 Qwen Code 设为默认手动审批模式。此次未发送问题。' });
      throw Object.assign(new Error('forbidden'), { code: 'forbidden' });
    }
    check(helpers.workspaceIdentity(spec.cwd) === spec.identity, 'stale');
    check(qwenPolicy(spec.cwd, helpers.regular) === spec.env.QWEN_CODE_SYSTEM_DEFAULTS_PATH, 'stale');
    turn.phase = 'init';
    agent.write({ type: 'user', message: { role: 'user', content: [{ type: 'text', text: turn.text }] },
      parent_tool_use_id: null, session_id: turn.expected });
    turn.text = undefined;
  }
  function reply(request_id, allow) {
    // 不回送 updatedInput、permission_suggestions 或“始终允许”，每一项只答复一次。
    agent.write({ type: 'control_response', response: { subtype: 'success', request_id,
      response: allow ? { behavior: 'allow' } : { behavior: 'deny', message: 'Declined' } } });
  }
  async function ask(turn, frame) {
    const { request, request_id: id } = frame;
    check(tag(id) && !turn.decisions.has(id) && turn.decisions.size < 96, 'stale');
    turn.decisions.add(id);
    check(request?.subtype === 'can_use_tool' && tag(request.tool_use_id));
    const call = turn.calls.get(request.tool_use_id);
    check(!call?.decision, 'stale');
    const file = !turn.approval && call && request.blocked_path == null &&
      request.tool_name === call.name && turn.tools.has(call.name) && isDeepStrictEqual(call.input, request.input) &&
      qwenFile(spec, helpers, call.name, request.input);
    if (call) delete call.input;
    if (!file) {
      if (call) call.decision = 'deny';
      reply(id, false);
      return agent.publish(turn, 'progress', { label: '已拒绝超出授权范围的请求' });
    }
    const approvalId = randomUUID();
    turn.approval = { id, approvalId, call, target: file };
    call.decision = 'pending';
    deadline(turn, 160_000);
    await agent.publish(turn, 'tool', { name: call.name, status: 'started' });
    await agent.publish(turn, 'approval', { approvalId, title: title(file), detail: file.path });
  }
  async function answer(turn, request, decision) {
    const { id, call, target: file } = request;
    const allow = decision === 'allow' && sameTarget(spec, helpers, file);
    clearTimeout(turn.timer);
    turn.approval = undefined;
    call.decision = allow ? 'allow' : 'deny';
    if (allow) call.file = file;
    reply(id, allow);
    if (!allow && decision === 'allow')
      await agent.publish(turn, 'progress', { label: '文件已变化，已拒绝这次操作' });
  }
  async function assistant(turn, message) {
    check(message?.role === 'assistant' && Array.isArray(message.content));
    await agent.model(turn, message.model);
    await agent.textBlocks(turn, message);
    for (const block of message.content) {
      if (block?.type !== 'tool_use') continue;
      check(tag(block.id) && tag(block.name) && !turn.calls.has(block.id) && record(block.input));
      check(turn.calls.size < 64, 'capacity');
      countInput(turn, block.input);
      turn.calls.set(block.id, { name: block.name, input: block.input });
    }
  }
  async function results(turn, message) {
    if (message?.role !== 'user' || !Array.isArray(message.content)) return;
    for (const block of message.content) {
      if (block?.type !== 'tool_result') continue;
      const call = turn.calls.get(block.tool_use_id);
      check(call && call.decision !== 'pending' && typeof block.is_error === 'boolean', 'stale');
      turn.calls.delete(block.tool_use_id);
      check(block.is_error || call.decision === 'allow', 'forbidden');
      const status = call.decision === 'deny' ? 'declined' : block.is_error ? 'failed' : 'completed';
      if (qwenFields.has(call.name)) await agent.publish(turn, 'tool.result', { name: call.name, status });
      if (status === 'completed' && call.file?.write)
        await agent.publish(turn, 'file', { path: call.file.path, action: call.file.action });
    }
  }
  async function frame(turn, row) {
    check(record(row) && !turn.complete);
    if (turn.phase === 'initialize' || turn.phase === 'permission') return handshake(turn, row);
    if (row.session_id != null) check(row.session_id === turn.expected, 'stale');
    check(row.parent_tool_use_id == null);
    if (turn.phase === 'init') {
      check(row.type === 'system' && row.subtype === 'init' && row.session_id === turn.expected &&
        row.qwen_code_version === spec.bin.version && row.permission_mode === 'default' &&
        Array.isArray(row.mcp_servers) && !row.mcp_servers.length && Array.isArray(row.tools));
      check(row.cwd === spec.cwd && helpers.workspaceIdentity(row.cwd) === spec.identity, 'stale');
      check(row.tools.every(name => qwenFields.has(name) &&
        spec.permissions.has(name === 'read_file' ? 'files.read' : 'files.write')), 'forbidden');
      turn.tools = new Set(row.tools);
      clearTimeout(turn.timer);
      turn.phase = 'running';
      agent.native = turn.expected;
      await agent.publish(turn, 'native.session', { id: agent.native });
      await agent.model(turn, row.model);
      return;
    }
    if (row.type === 'control_request') return ask(turn, row);
    check(row.session_id === turn.expected, 'stale');
    check(!row.error && !row.is_error && row.type !== 'error', 'unavailable');
    if (row.type === 'stream_event') {
      const event = row.event;
      if (event?.type === 'message_start') turn.message++;
      if (event?.type === 'content_block_delta' && event.delta?.type === 'text_delta') {
        check(Number.isInteger(event.index) && event.index >= 0 && event.index < 1024);
        await agent.append(turn, turn.message + '.' + event.index, event.delta.text);
      }
    } else if (row.type === 'assistant') {
      await assistant(turn, row.message);
    } else if (row.type === 'user') {
      await results(turn, row.message);
    } else if (row.type === 'result') {
      check(row.subtype === 'success' && row.is_error === false && row.terminal_reason === 'completed' &&
        !turn.approval && !turn.calls.size, 'unavailable');
      if (!turn.bytes) await agent.append(turn, 'final', row.result);
      check(turn.bytes, 'unavailable');
      turn.complete = true;
      agent.proc.child.stdin.end();
      deadline(turn, 10_000);
    } else {
      check(row.type === 'system' && row.subtype !== 'init');
    }
  }
  return { start, frame, answer };
}

module.exports = { qwen, qwenPolicy, check, record, tag, countInput, target, sameTarget, title };
