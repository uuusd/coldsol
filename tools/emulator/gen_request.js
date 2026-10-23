// Usage: node gen_request.js <node_modules> <sol-keyring dist> <outdir> <sol|usdc|usdc-decoy>
// Writes request.parts (comma separated UR parts) and state.json (message + requestId) for later verification.
const [modDir, keyringFile, out, kind] = process.argv.slice(2);
const Module = require('module'); process.env.NODE_PATH = modDir; Module._initPaths();
const fs = require('fs'), path = require('path');
const { UREncoder } = require('@ngraveio/bc-ur');
const { CryptoMultiAccounts } = require('@keystonehq/bc-ur-registry');
const { URDecoder } = require('@ngraveio/bc-ur');
const web3 = require('@solana/web3.js');
const { BaseKeyring } = require(keyringFile);

class CaptureKeyring extends BaseKeyring {
  constructor() { super(); this.getInteraction = () => ({ requestSignature: async (req) => {
    const enc = new UREncoder(req.toUR(), 200);
    const parts = []; for (let i = 0; i < enc.fragmentsLength * 2; i++) parts.push(enc.nextPart().toUpperCase());
    fs.writeFileSync(path.join(out, 'request.parts'), parts.join(','));
    throw new Error('captured');
  } }); }
}
const d = new URDecoder();
for (const l of fs.readFileSync(path.join(out, 'parts.txt'), 'utf8').split('\n').filter(Boolean)) { d.receivePart(l); if (d.isComplete()) break; }
const kr = new CaptureKeyring(); kr.syncKeyring(CryptoMultiAccounts.fromCBOR(d.resultUR().cbor));
const me = new web3.PublicKey(kr.getAccounts()[0].pubKey);
const friend = new web3.PublicKey('9WzDXwBbmkg8ZTbNMqUxvQRAyrZzDsGYdLVL9zYtAWWM');
const blockhash = web3.Keypair.generate().publicKey.toBase58();
const TOKEN = new web3.PublicKey('TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA');
const ATA = new web3.PublicKey('ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL');
const USDC = new web3.PublicKey('EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v');
const ata = (o) => web3.PublicKey.findProgramAddressSync([o.toBuffer(), TOKEN.toBuffer(), USDC.toBuffer()], ATA)[0];
let ixs;
if (kind === 'stake') {
  ixs = null; // built below: a seeded stake account owned by us, delegated to a validator (Solflare-style native staking)
} else if (kind === 'close') {
  // Close our USDC account and send its balance to a stranger: must be shown as a red transfer.
  ixs = [new web3.TransactionInstruction({ programId: TOKEN, data: Buffer.from([9]), keys: [
    { pubkey: ata(me), isSigner: false, isWritable: true }, { pubkey: friend, isSigner: false, isWritable: true },
    { pubkey: me, isSigner: true, isWritable: false }] })];
} else if (kind === 'sol') {
  ixs = [web3.ComputeBudgetProgram.setComputeUnitPrice({ microLamports: 20000 }), web3.SystemProgram.transfer({ fromPubkey: me, toPubkey: friend, lamports: 250_000_000 })];
} else {
  const data = Buffer.alloc(10); data[0] = 12; data.writeBigUInt64LE(42_000_000n, 1); data[9] = 6;
  const dst = kind === 'usdc-decoy' ? web3.Keypair.generate().publicKey : ata(friend);
  ixs = [];
  if (kind === 'usdc-decoy') ixs.push(new web3.TransactionInstruction({ programId: ATA, data: Buffer.from([1]), keys: [
      { pubkey: me, isSigner: true, isWritable: true }, { pubkey: ata(friend), isSigner: false, isWritable: true },
      { pubkey: friend, isSigner: false, isWritable: false }, { pubkey: USDC, isSigner: false, isWritable: false },
      { pubkey: web3.SystemProgram.programId, isSigner: false, isWritable: false }, { pubkey: TOKEN, isSigner: false, isWritable: false }] }));
  ixs.push(new web3.TransactionInstruction({ programId: TOKEN, data, keys: [
    { pubkey: ata(me), isSigner: false, isWritable: true }, { pubkey: USDC, isSigner: false, isWritable: false },
    { pubkey: dst, isSigner: false, isWritable: true }, { pubkey: me, isSigner: true, isWritable: false }] }));
}
if (kind === 'stake') {
  const seeded = new web3.PublicKey(require('crypto').createHash('sha256')
    .update(Buffer.concat([me.toBuffer(), Buffer.from('stake:0'), web3.StakeProgram.programId.toBuffer()])).digest());
  ixs = [...web3.StakeProgram.createAccountWithSeed({ fromPubkey: me, stakePubkey: seeded, basePubkey: me, seed: 'stake:0',
      authorized: new web3.Authorized(me, me), lamports: 3_000_000_000 }).instructions,
    ...web3.StakeProgram.delegate({ stakePubkey: seeded, authorizedPubkey: me, votePubkey: new web3.PublicKey('CertusDeBmqN8ZawdkxK5kFGMwBXdudvWHYwtNgNhvLu') }).instructions];
}
const msg = new web3.TransactionMessage({ payerKey: me, recentBlockhash: blockhash, instructions: ixs }).compileToV0Message().serialize();
fs.writeFileSync(path.join(out, 'state.json'), JSON.stringify({ message: Buffer.from(msg).toString('hex'), signer: me.toBase58() }));
kr.signTransaction(me.toBase58(), Buffer.from(msg)).catch(e => { if (e.message !== 'captured') throw e;
  console.log(kind, 'request frames:', fs.readFileSync(path.join(out, 'request.parts'), 'utf8').split(',').length, 'friend ATA', ata(friend).toBase58()); });
