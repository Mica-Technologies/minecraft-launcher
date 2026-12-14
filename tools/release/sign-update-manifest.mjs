#!/usr/bin/env node
// Writes and signs the update manifest the launchers check before installing an update.
//
//   UPDATE_SIGNING_KEY=<base64 PKCS#8> node tools/release/sign-update-manifest.mjs <tag> <out-dir> <file>...
//
// Produces <out-dir>/SHA256SUMS and <out-dir>/SHA256SUMS.sig. Each file is listed under the name
// GitHub publishes it as: its base name with each space turned into a dot (GitHub renames uploads
// that way). A name with any other character outside [A-Za-z0-9._+-] stops the job, because how
// GitHub would rename it is not known and a list that does not match would refuse every update. The format is fixed: the
// launchers parse it strictly, so change it only together with them.

import { createHash, createPrivateKey, createPublicKey, sign, verify } from 'node:crypto';
import { readFileSync, writeFileSync, mkdirSync } from 'node:fs';
import { basename, join } from 'node:path';

const [tag, outDir, ...files] = process.argv.slice(2);
if (!tag || !outDir || files.length === 0) {
  console.error('usage: sign-update-manifest.mjs <tag> <out-dir> <file>...');
  process.exit(2);
}
const secret = process.env.UPDATE_SIGNING_KEY;
if (!secret) {
  console.error('UPDATE_SIGNING_KEY is not set');
  process.exit(2);
}
if (!/^[A-Za-z0-9._+-]+$/.test(tag)) {
  console.error(`unexpected tag: ${tag}`);
  process.exit(2);
}

const privateKey = createPrivateKey({ key: Buffer.from(secret.trim(), 'base64'), format: 'der', type: 'pkcs8' });
const spki = createPublicKey(privateKey).export({ format: 'der', type: 'spki' });
const raw = spki.subarray(spki.length - 32);
const keyId = createHash('sha256').update(raw).digest('hex').slice(0, 16);

const entries = new Map();
for (const file of files) {
  const name = basename(file).replace(/ /g, ".");
  if (!name || !/^[A-Za-z0-9._+-]+$/.test(name)) {
    console.error(`unusable asset name: ${JSON.stringify(name)}`);
    process.exit(1);
  }
  if (entries.has(name)) {
    console.error(`two files would upload as ${name}`);
    process.exit(1);
  }
  entries.set(name, createHash('sha256').update(readFileSync(file)).digest('hex'));
}
const names = [...entries.keys()].sort((a, b) => Buffer.compare(Buffer.from(a), Buffer.from(b)));

let manifest = `mmcl-update-manifest 1\nkey ${keyId}\ntag ${tag}\n`;
for (const name of names) manifest += `${entries.get(name)}  ${name}\n`;
const bytes = Buffer.from(manifest, 'utf8');
const signature = sign(null, bytes, privateKey);
if (!verify(null, bytes, createPublicKey(privateKey), signature)) {
  console.error('signature did not verify');
  process.exit(1);
}

mkdirSync(outDir, { recursive: true });
writeFileSync(join(outDir, 'SHA256SUMS'), bytes);
writeFileSync(join(outDir, 'SHA256SUMS.sig'), signature.toString('base64') + '\n');
console.log(manifest);
console.log(`signed with key ${keyId}`);
