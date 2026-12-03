import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp, readFile, readdir, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {gunzipSync} from 'node:zlib';
import {archiveSnapshot} from './linkage-archive.mjs';

test('first observation survives repeated publication; changed same-month contents remain distinct', async t => {
  const dir = await mkdtemp(join(tmpdir(),'linkage-archive-test-'));
  t.after(() => rm(dir,{recursive:true,force:true}));
  const file = join(dir,'current.json');
  const snapshot = {schema:1,month:'2026-11',membershipDate:'2026-11-30',stocks:{},sectors:{}};
  await writeFile(file, JSON.stringify(snapshot));
  const day = new Date('2026-11-30T08:00Z');
  const first = await archiveSnapshot(file,dir,day);
  const later = new Date('2026-12-02T08:00Z');
  assert.equal(await archiveSnapshot(file,dir,later), first);
  assert.equal(JSON.parse(gunzipSync(await readFile(first)).toString().split('\n')[0]).archivedAt, day.toISOString());
  await writeFile(file, JSON.stringify({...snapshot, metricVersion:2}));
  const next = await Promise.all([archiveSnapshot(file,dir,later),archiveSnapshot(file,dir,later)]);
  assert.notEqual(next[0],first);
  assert.equal(next[0],next[1]);
  assert.equal((await readdir(join(dir,snapshot.month))).length,2);
});
