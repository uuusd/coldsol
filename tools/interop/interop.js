// Usage: node interop.js <node_modules dir> <sol-keyring dist file> <exchange dir> <gradle project dir>
const [modDir, keyringFile, xdir, projDir] = process.argv.slice(2);
const Module = require('module');
process.env.NODE_PATH = modDir; Module._initPaths();
const fs = require('fs'), path = require('path'), { execSync } = require('child_process');
const { URDecoder, UREncoder } = require('@ngraveio/bc-ur');
const { CryptoMultiAccounts } = require('@keystonehq/bc-ur-registry');
const { SolSignature } = require('@keystonehq/bc-ur-registry-sol');
const web3 = require('@solana/web3.js');
const { BaseKeyring } = require(keyringFile);

function gradle(test) {
  execSync(`./gradlew --no-daemon -q testDebugUnitTest --tests 'org.coldsol.signer.InteropTest.${test}' --rerun`,
    { cwd: projDir, env: { ...process.env, COLDSOL_INTEROP_DIR: xdir }, stdio: 'inherit' });
}
function decodeParts(file) {
  const d = new URDecoder();
  for (const line of fs.readFileSync(file, 'utf8').split('\n').filter(Boolean)) { d.receivePart(line); if (d.isComplete()) break; }
  if (!d.isSuccess()) throw new Error('UR decode failed: ' + d.resultError());
  return d.resultUR();
}

class FileKeyring extends BaseKeyring {
  constructor() {
    super();
    this.getInteraction = () => ({
      requestSignature: async (solSignRequest) => {
        const enc = new UREncoder(solSignRequest.toUR(), 100);   // small fragments => animated QR path
        const parts = []; for (let i = 0; i < enc.fragmentsLength * 2; i++) parts.push(enc.nextPart().toUpperCase());
        fs.writeFileSync(path.join(xdir, 'request.txt'), parts.join('\n'));
        console.log(`  request: ${parts.length} QR frames`);
        gradle('signJsRequest');
        console.log('  ColdSol review:\n    ' + fs.readFileSync(path.join(xdir, 'review.txt'), 'utf8').split('\n').join('\n    '));
        const ur = decodeParts(path.join(xdir, 'signature.txt'));
        if (ur.type !== 'sol-signature') throw new Error('bad type ' + ur.type);
        return SolSignature.fromCBOR(ur.cbor);
      },
    });
  }
}

(async () => {
  gradle('writeSyncUr');
  const ur = decodeParts(path.join(xdir, 'sync.txt'));
  console.log('sync UR type:', ur.type);
  const kr = new FileKeyring();
  kr.syncKeyring(CryptoMultiAccounts.fromCBOR(ur.cbor));
  console.log('xfp:', kr.xfp, 'device:', kr.device, 'name:', kr.name);
  const accts = kr.getAccounts();
  console.log('accounts:', accts.length, accts.slice(0, 2));
  if (accts[0].pubKey !== 'HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk') throw new Error('account 0 mismatch');

  const me = new web3.PublicKey(accts[0].pubKey), to = new web3.PublicKey(accts[1].pubKey);
  const blockhash = web3.Keypair.generate().publicKey.toBase58();

  // 1) legacy SOL transfer with priority fee, as Solflare builds it
  const tx = new web3.Transaction({ feePayer: me, recentBlockhash: blockhash }).add(
    web3.ComputeBudgetProgram.setComputeUnitLimit({ units: 1000 }),
    web3.ComputeBudgetProgram.setComputeUnitPrice({ microLamports: 50000 }),
    web3.SystemProgram.transfer({ fromPubkey: me, toPubkey: to, lamports: 1_234_000_000 }));
  console.log('\n[legacy SOL transfer]');
  const sig1 = await kr.signTransaction(me.toBase58(), tx.serializeMessage());
  tx.addSignature(me, Buffer.from(sig1));
  console.log('  signature valid on web3.js Transaction:', tx.verifySignatures());

  // 2) v0 USDC TransferChecked + create-ATA-idempotent
  const TOKEN = new web3.PublicKey('TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA');
  const ATA = new web3.PublicKey('ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL');
  const USDC = new web3.PublicKey('EPjFWdd5AufqSSqeM2qN1xzybapC8G4wEGGkZwyTDt1v');
  const ata = (owner) => web3.PublicKey.findProgramAddressSync([owner.toBuffer(), TOKEN.toBuffer(), USDC.toBuffer()], ATA)[0];
  const src = ata(me), dst = ata(to);
  const data = Buffer.alloc(10); data[0] = 12; data.writeBigUInt64LE(25_500_000n, 1); data[9] = 6;
  const ixs = [
    new web3.TransactionInstruction({ programId: ATA, data: Buffer.from([1]), keys: [
      { pubkey: me, isSigner: true, isWritable: true }, { pubkey: dst, isSigner: false, isWritable: true },
      { pubkey: to, isSigner: false, isWritable: false }, { pubkey: USDC, isSigner: false, isWritable: false },
      { pubkey: web3.SystemProgram.programId, isSigner: false, isWritable: false }, { pubkey: TOKEN, isSigner: false, isWritable: false }] }),
    new web3.TransactionInstruction({ programId: TOKEN, data, keys: [
      { pubkey: src, isSigner: false, isWritable: true }, { pubkey: USDC, isSigner: false, isWritable: false },
      { pubkey: dst, isSigner: false, isWritable: true }, { pubkey: me, isSigner: true, isWritable: false }] }),
  ];
  const vtx = new web3.VersionedTransaction(new web3.TransactionMessage({ payerKey: me, recentBlockhash: blockhash, instructions: ixs }).compileToV0Message());
  console.log('\n[v0 USDC transfer]  expected dst ATA', dst.toBase58());
  const sig2 = await kr.signTransaction(me.toBase58(), Buffer.from(vtx.message.serialize()));
  vtx.addSignature(me, sig2);
  const { ed25519 } = require('@noble/curves/ed25519');
  console.log('  signature valid (ed25519 over v0 message):', ed25519.verify(sig2, vtx.message.serialize(), me.toBytes()));

  // 3) off-chain message
  console.log('\n[signMessage]');
  const msg = Buffer.from('Sign in to example.com: nonce 42');
  const sig3 = await kr.signMessage(me.toBase58(), msg);
  console.log('  message signature valid:', ed25519.verify(sig3, msg, me.toBytes()));
})().catch(e => { console.error('FAILED', e); process.exit(1); });
