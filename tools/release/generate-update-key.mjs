#!/usr/bin/env node
// Generates the Ed25519 key pair that signs launcher update manifests.
//
// Run it on a machine you trust:   node tools/release/generate-update-key.mjs
//
// It prints three values:
//   UPDATE_SIGNING_KEY  the private key. Put it in the GitHub secret of that name in the protected
//                       "release" environment, keep one offline backup, and nowhere else.
//   public key          base64 of the raw 32-byte public key: goes into both launchers.
//   key id              names the key inside each signed manifest.
//
// Nothing is written to disk.

import { generateKeyPairSync, createHash } from 'node:crypto';

const { publicKey, privateKey } = generateKeyPairSync('ed25519');
const pkcs8 = privateKey.export({ format: 'der', type: 'pkcs8' });
const spki = publicKey.export({ format: 'der', type: 'spki' });
const raw = spki.subarray(spki.length - 32);
const keyId = createHash('sha256').update(raw).digest('hex').slice(0, 16);

console.log('UPDATE_SIGNING_KEY (secret, keep private):');
console.log(pkcs8.toString('base64'));
console.log('');
console.log('Public key (raw, base64), safe to share:');
console.log(raw.toString('base64'));
console.log('');
console.log('Key id:');
console.log(keyId);
