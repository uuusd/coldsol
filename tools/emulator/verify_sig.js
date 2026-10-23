// Usage: node verify_sig.js <node_modules> <dir with sig.txt + state.json>
const [modDir, dir] = process.argv.slice(2);
const Module = require('module'); process.env.NODE_PATH = modDir; Module._initPaths();
const fs = require('fs'), path = require('path');
const { URDecoder } = require('@ngraveio/bc-ur');
const { SolSignature } = require('@keystonehq/bc-ur-registry-sol');
const { ed25519 } = require('@noble/curves/ed25519');
const bs58 = require('bs58');
const d = new URDecoder(); d.receivePart(fs.readFileSync(path.join(dir, 'sig.txt'), 'utf8').trim());
const sig = SolSignature.fromCBOR(d.resultUR().cbor);
const st = JSON.parse(fs.readFileSync(path.join(dir, 'state.json')));
console.log('type', d.resultUR().type, 'requestId present', !!sig.getRequestId(), 'sig bytes', sig.getSignature().length);
console.log('ed25519 valid over Solflare message:', ed25519.verify(sig.getSignature(), Buffer.from(st.message, 'hex'), bs58.decode(st.signer)));
