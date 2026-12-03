import {createHash, randomUUID} from 'node:crypto';
import {link, mkdir, readFile, unlink, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {gzipSync, gunzipSync} from 'node:zlib';

/** First observed time is kept with the exact snapshot bytes, including when a month is rebuilt. */
export async function archiveSnapshot(file, directory, now = new Date()) {
  const raw = await readFile(file);
  const snapshot = JSON.parse(raw);
  if (snapshot.schema !== 1 || !/^\d{4}-(0[1-9]|1[0-2])$/.test(snapshot.month) ||
      !snapshot.stocks || !snapshot.sectors || !snapshot.membershipDate?.startsWith(snapshot.month + '-')) {
    throw Error('无法归档，月度快照标识不完整。');
  }
  const hash = createHash('sha256').update(raw).digest('hex');
  const folder = join(directory, snapshot.month);
  const destination = join(folder, hash + '.jsonl.gz');
  await mkdir(folder, {recursive:true});
  const metadata = {archivedAt:now.toISOString(), sha256:hash};
  const temp = join(folder, '.' + randomUUID() + '.tmp');
  try {
    const bytes = Buffer.concat([Buffer.from(JSON.stringify(metadata) + '\n'), raw]);
    await writeFile(temp, gzipSync(bytes), {flag:'wx'});
    // Linking an already complete file makes concurrent writers preserve the first observation.
    try { await link(temp, destination); }
    catch (error) {
      if (error.code !== 'EEXIST') throw error;
      const existing = gunzipSync(await readFile(destination));
      const split = existing.indexOf(10);
      if (split < 0 || JSON.parse(existing.subarray(0,split)).sha256 !== hash ||
          !existing.subarray(split + 1).equals(raw)) throw Error('已有联动归档未通过校验。');
    }
  } finally { await unlink(temp).catch(error => { if (error.code !== 'ENOENT') throw error; }); }
  return destination;
}
