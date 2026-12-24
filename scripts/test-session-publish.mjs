// 只操作本次独占的临时目录。Android ARM64 仪器测试另行验证真实扩展与官方 DSH。
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { link, lstat, mkdir, mkdtemp, readFile, realpath, rm, symlink, writeFile } from 'node:fs/promises';
import { linkSync } from 'node:fs';
import support from '../app/src/main/assets/dsh-startup/session-publish.cjs';

const home = '/dsh-data';
const log = 'session.v3.jsonl';
const prefix = home + '/sessions/project/abc/';
const source = name => name + '.0123456789ab.tmp';

test('仅识别已知 JSONL 临时名以及同种压缩方式的迁移提交', () => {
  for (const suffix of ['.jsonl', '.jsonl.zstd']) {
    for (const name of ['session', 'session.v1', 'session.v123']) {
      const file = prefix + name + suffix;
      assert(support.sessionPair(home, source(file), file));
      assert(support.sessionPair(home, prefix + 'session.migration.0123456789abcdef' + suffix + '.tmp', file));
    }
  }
  for (const file of [prefix + 'session.v0.jsonl', prefix + 'session.v01.jsonl', prefix + 'other.jsonl',
    prefix + '../' + log, prefix + 'x/' + log, prefix + '/' + log, prefix + log + '\0', '/tmp/' + log,
    home + '/sessions-other/a/b/' + log, prefix + log + '.gz']) {
    assert.equal(support.sessionPair(home, source(file), file), false);
  }
  for (const src of [undefined, {}, 4, Buffer.from(log), source(log), prefix + log + '.tmp',
    prefix + 'session.migration.0123456789abcdef.jsonl.zstd.tmp', prefix + 'session.jsonl.0123456789ab.tmp',
    prefix.replace('/abc/', '/other/') + source(log), source(prefix + log) + '/..']) {
    assert.equal(support.sessionPair(home, src, prefix + log), false);
  }
});

test('ESM 调用只在指定的会话提交时进入原子操作，冲突不损坏旧记录', async () => {
  const base = await realpath(await mkdtemp(join(tmpdir(), 'douya-session-')));
  const previous = process.env.DSH_HOME;
  const dir = join(base, 'sessions', 'project', 'id');
  const file = join(dir, log);
  const src = source(file);
  try {
    process.env.DSH_HOME = base;
    await mkdir(dir, {recursive: true});
    await writeFile(src, 'first');
    let calls = 0;
    support.install((fd, from, to) => {
      assert(Number.isInteger(fd) && fd >= 0);
      assert.equal(from, source(log));
      assert.equal(to, log);
      // 宿主用普通硬链接模拟排他成功与冲突，真实实现仅在 Android 设备上运行。
      calls++;
      try { linkSync(src, file); return 0; } catch (error) { return -error.errno; }
    });
    await link(src, file);
    await rm(src, {force: true});
    assert((await lstat(file)).isFile());
    await writeFile(src, 'other');
    await assert.rejects(link(src, file), {code: 'EEXIST'});
    assert.equal(await readFile(file, 'utf8'), 'first');
    assert.equal(await readFile(src, 'utf8'), 'other');
    await link(src, join(dir, 'ordinary'));
    await rm(src);
    await symlink(file, src);
    await assert.rejects(link(src, file), {code: 'EACCES'});
    const alias = join(base, 'sessions', 'project', 'alias');
    await symlink(dir, alias);
    await assert.rejects(link(source(join(alias, log)), join(alias, log)), {code: 'EACCES'});
    assert.equal(calls, 2);
  } finally {
    if (previous === undefined) delete process.env.DSH_HOME;
    else process.env.DSH_HOME = previous;
    await rm(base, {force: true, recursive: true});
  }
});
