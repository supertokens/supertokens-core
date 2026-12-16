/**
 * Writes the fixture of the core's FalconR3Test: a round-3 Falcon-512 key pair in the format the
 * core stores it in, and a JWS signed with it by @noble/post-quantum. The core's test verifies
 * that token, so the fixture shows the core and an implementation it shares no code with agree on
 * the key and signature encodings.
 *
 * It only needs running again to replace the fixture (needs Node 20.19 or later):
 *
 *   npm run generate-falcon-r3-fixture
 *
 * which writes ../src/test/resources/signingkeys/falcon-r3-noble-fixture.json, or pass another
 * path as the first argument.
 */
import * as fs from 'fs';
import * as path from 'path';
import { falcon512 } from '@noble/post-quantum/falcon.js';

const JWS_ALG = 'https://supertokens.com/jose/alg/falcon-512-round3';
const KID = 'noble-falcon-r3-fixture';

// The round-3 encodings: the header byte carries logn = 9 for Falcon-512.
const PUBLIC_KEY_LENGTH = 897;
const PUBLIC_KEY_HEADER = 0x09;
const PRIVATE_KEY_LENGTH = 1281;
const PRIVATE_KEY_HEADER = 0x59;
const SIGNATURE_HEADER = 0x39;
const NONCE_LENGTH = 40;
// The longest signature the core accepts; the round-3 reference implementation never emits a
// longer one, but this library can.
const SIGNATURE_MAX_LENGTH = 689;

const DEFAULT_OUTPUT = path.join(
  __dirname,
  '../../../src/test/resources/signingkeys/falcon-r3-noble-fixture.json'
);

function base64Url(bytes: Uint8Array | string): string {
  return Buffer.from(bytes).toString('base64url');
}

function main() {
  const output = process.argv[2] ?? DEFAULT_OUTPUT;

  const { publicKey, secretKey } = falcon512.keygen();
  if (publicKey.length !== PUBLIC_KEY_LENGTH || publicKey[0] !== PUBLIC_KEY_HEADER) {
    throw new Error('Unexpected Falcon-512 public key encoding');
  }
  if (secretKey.length !== PRIVATE_KEY_LENGTH || secretKey[0] !== PRIVATE_KEY_HEADER) {
    throw new Error('Unexpected Falcon-512 private key encoding');
  }

  const header = { alg: JWS_ALG, typ: 'JWT', kid: KID };
  const payload = {
    sub: '7c1a4f4e-5f1c-4b61-9d36-0d1f4c9a2b11',
    iat: 1700000000,
    exp: 1700003600,
  };
  const signingInput = base64Url(JSON.stringify(header)) + '.' + base64Url(JSON.stringify(payload));
  const message = Buffer.from(signingInput, 'ascii');

  // A detached signature: the header byte, the nonce, the compressed body.
  let signature: Uint8Array;
  do {
    signature = falcon512.sign(message, secretKey);
  } while (signature.length > SIGNATURE_MAX_LENGTH);
  if (signature[0] !== SIGNATURE_HEADER || signature.length <= 1 + NONCE_LENGTH) {
    throw new Error('Unexpected Falcon-512 signature encoding');
  }
  if (!falcon512.verify(signature, message, publicKey)) {
    throw new Error('The signature does not verify');
  }

  const fixture = {
    generatedWith: '@noble/post-quantum falcon512',
    // "<base64 public key>|<base64 private key>", as the core stores a Falcon-R3 key
    key:
      Buffer.from(publicKey).toString('base64') + '|' + Buffer.from(secretKey).toString('base64'),
    kid: KID,
    jws: signingInput + '.' + base64Url(signature),
  };
  fs.writeFileSync(output, JSON.stringify(fixture, null, 2) + '\n');
  console.log(`Wrote ${output} (signature of ${signature.length} bytes)`);
}

main();
