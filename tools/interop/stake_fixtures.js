// Builds stake transactions with @solana/web3.js's StakeProgram and prints "name hex" lines, used as
// fixtures by StakeTest so the parser is checked against the reference encoder.
// usage: node stake_fixtures.js <node_modules dir> > app/src/test/resources/stake_fixtures.txt
const web3 = require(require('path').join(process.argv[2], '@solana/web3.js'));
const { StakeProgram, Authorized, Lockup, StakeAuthorizationLayout, Keypair, PublicKey, TransactionMessage } = web3;

const me = new PublicKey('HAgk14JpMQLgt6rVgv7cBQFJWFto5Dqxi472uT3DKpqk'); // "abandon … about", account 1
const kp = (n) => Keypair.fromSeed(Uint8Array.from({ length: 32 }, () => n));
const stake = kp(1).publicKey, stake2 = kp(2).publicKey, attacker = kp(3).publicKey;
const vote = new PublicKey('CertusDeBmqN8ZawdkxK5kFGMwBXdudvWHYwtNgNhvLu');
const blockhash = new PublicKey(Uint8Array.from({ length: 32 }, () => 7)).toBase58();
const seedAddr = (seed) => PublicKey.createWithSeed(me, seed, StakeProgram.programId);

const msg = (ixs, payer = me) =>
  Buffer.from(new TransactionMessage({ payerKey: payer, recentBlockhash: blockhash, instructions: ixs }).compileToLegacyMessage().serialize()).toString('hex');
const ixs = (tx) => tx.instructions;

(async () => {
  const seeded = await seedAddr('stake:0');
  const seeded2 = await seedAddr('stake:1');
  const out = {
    create_delegate: msg([
      ...ixs(StakeProgram.createAccount({ fromPubkey: me, stakePubkey: stake, authorized: new Authorized(me, me), lamports: 5_000_000_000 })),
      ...ixs(StakeProgram.delegate({ stakePubkey: stake, authorizedPubkey: me, votePubkey: vote })),
    ]),
    create_seed_delegate: msg([
      ...ixs(StakeProgram.createAccountWithSeed({ fromPubkey: me, stakePubkey: seeded, basePubkey: me, seed: 'stake:0', authorized: new Authorized(me, me), lamports: 2_500_000_000 })),
      ...ixs(StakeProgram.delegate({ stakePubkey: seeded, authorizedPubkey: me, votePubkey: vote })),
    ]),
    create_foreign_withdrawer: msg(ixs(StakeProgram.createAccount({ fromPubkey: me, stakePubkey: stake, authorized: new Authorized(me, attacker), lamports: 5_000_000_000 }))),
    create_lockup: msg(ixs(StakeProgram.createAccount({ fromPubkey: me, stakePubkey: stake, authorized: new Authorized(me, me), lockup: new Lockup(1893456000, 0, attacker), lamports: 5_000_000_000 }))),
    deactivate: msg(ixs(StakeProgram.deactivate({ stakePubkey: stake, authorizedPubkey: me }))),
    withdraw_self: msg(ixs(StakeProgram.withdraw({ stakePubkey: stake, authorizedPubkey: me, toPubkey: me, lamports: 5_002_282_880 }))),
    withdraw_other: msg(ixs(StakeProgram.withdraw({ stakePubkey: stake, authorizedPubkey: me, toPubkey: attacker, lamports: 1_000_000_000 }))),
    authorize_withdrawer_other: msg(ixs(StakeProgram.authorize({ stakePubkey: stake, authorizedPubkey: me, newAuthorizedPubkey: attacker, stakeAuthorizationType: StakeAuthorizationLayout.Withdrawer }))),
    authorize_staker_other: msg(ixs(StakeProgram.authorize({ stakePubkey: stake, authorizedPubkey: me, newAuthorizedPubkey: attacker, stakeAuthorizationType: StakeAuthorizationLayout.Staker }))),
    split: msg(ixs(StakeProgram.split({ stakePubkey: stake, authorizedPubkey: me, splitStakePubkey: stake2, lamports: 1_000_000_000 }, 2_282_880))),
    split_seed: msg(ixs(StakeProgram.splitWithSeed({ stakePubkey: stake, authorizedPubkey: me, splitStakePubkey: seeded2, basePubkey: me, seed: 'stake:1', lamports: 1_000_000_000 }, 2_282_880))),
    merge: msg(ixs(StakeProgram.merge({ stakePubkey: stake, sourceStakePubKey: stake2, authorizedPubkey: me }))),
  };
  for (const [k, v] of Object.entries(out)) console.log(k, v);
})();
