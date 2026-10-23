// Usage: node sync_check.js <node_modules> <sol-keyring dist> <parts.txt>
const [modDir, keyringFile, partsFile] = process.argv.slice(2);
const Module = require('module'); process.env.NODE_PATH = modDir; Module._initPaths();
const fs = require('fs');
const { URDecoder } = require('@ngraveio/bc-ur');
const { CryptoMultiAccounts } = require('@keystonehq/bc-ur-registry');
const { BaseKeyring } = require(keyringFile);
const d = new URDecoder();
for (const l of fs.readFileSync(partsFile, 'utf8').split('\n').filter(Boolean)) { d.receivePart(l); if (d.isComplete()) break; }
console.log('complete:', d.isComplete(), 'success:', d.isSuccess(), 'type:', d.resultUR().type);
const kr = new BaseKeyring();
kr.syncKeyring(CryptoMultiAccounts.fromCBOR(d.resultUR().cbor));
console.log('xfp', kr.xfp, 'device', kr.device, 'accounts', kr.getAccounts().length);
console.log(kr.getAccounts().slice(0, 3).map(a => a.hdPath + ' ' + a.pubKey).join('\n'));
