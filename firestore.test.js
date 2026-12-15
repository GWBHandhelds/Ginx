const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_101";
const BOB_UID = "bob_uid_202";
const VALID_SHA = "a".repeat(64);

const [emulatorHost, emulatorPortStr] = (process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085").split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

function pastDate(offsetMs = 5000) {
  return new Date(Date.now() - offsetMs);
}

test("Unauthenticated user: denied across all SaveVault collections", async () => {
  const unauthDb = testEnv.unauthenticatedContext().firestore();
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/devices`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/games`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/games/game_1/saves`).get());
  await assertFails(unauthDb.collection(`users/${ALICE_UID}/games/game_1/saves/save_1/chunks`).get());
  await assertFails(
    unauthDb.doc(`users/${ALICE_UID}/games/game_1`).set({
      userId: ALICE_UID,
      gameTitle: "RetroArch",
      folderLabel: "RetroArch Saves",
      category: "EMULATOR",
      saveCount: 1,
      totalBytes: 1024,
      lastSyncedDevice: "Pixel 9",
      lastSyncedAt: pastDate(),
      createdAt: pastDate(),
      updatedAt: pastDate(),
    })
  );
});

test("Cross-user isolation: Bob cannot read, list, write, or delete Alice's vault data", async () => {
  const now = pastDate(10000);
  await testEnv.withSecurityRulesDisabled(async (ctx) => {
    const adminDb = ctx.firestore();
    await adminDb.doc(`users/${ALICE_UID}/devices/dev_1`).set({
      userId: ALICE_UID,
      deviceName: "Pixel 9",
      manufacturer: "Google",
      androidVersion: "16",
      linkedFoldersCount: 2,
      lastSeenAt: now,
      createdAt: now,
      updatedAt: now,
    });
    await adminDb.doc(`users/${ALICE_UID}/games/game_1`).set({
      userId: ALICE_UID,
      gameTitle: "Stardew Valley",
      folderLabel: "Stardew Saves",
      category: "INDIE",
      saveCount: 1,
      totalBytes: 4096,
      lastSyncedDevice: "Pixel 9",
      lastSyncedAt: now,
      createdAt: now,
      updatedAt: now,
    });
    await adminDb.doc(`users/${ALICE_UID}/games/game_1/saves/save_1`).set({
      userId: ALICE_UID,
      gameId: "game_1",
      fileName: "farm_save.sav",
      relativePath: "Saves/farm_save.sav",
      fileExtension: "sav",
      originalBytes: 4096,
      compressedBytes: 1024,
      sha256: VALID_SHA,
      chunkCount: 1,
      deviceId: "dev_1",
      deviceName: "Pixel 9",
      localModifiedAtMs: Date.now() - 20000,
      createdAt: now,
      updatedAt: now,
    });
    await adminDb.doc(`users/${ALICE_UID}/games/game_1/saves/save_1/chunks/chunk_0`).set({
      userId: ALICE_UID,
      saveId: "save_1",
      chunkIndex: 0,
      payloadBase64: "H4sIAAAAAAAAA==",
      createdAt: now,
    });
  });

  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  await assertFails(bobDb.collection(`users/${ALICE_UID}/devices`).get());
  await assertFails(bobDb.collection(`users/${ALICE_UID}/games`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/games/game_1`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/games/game_1/saves/save_1`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/games/game_1/saves/save_1/chunks/chunk_0`).get());
  await assertFails(bobDb.doc(`users/${ALICE_UID}/games/game_1`).update({ gameTitle: "Hijacked" }));
  await assertFails(bobDb.doc(`users/${ALICE_UID}/games/game_1`).delete());
  await assertFails(
    bobDb.doc(`users/${ALICE_UID}/devices/dev_bob`).set({
      userId: BOB_UID,
      deviceName: "Spoof",
      manufacturer: "Evil",
      androidVersion: "16",
      linkedFoldersCount: 0,
      lastSeenAt: pastDate(),
      createdAt: pastDate(),
      updatedAt: pastDate(),
    })
  );
});

test("Authenticated owner: SyncDevice create, partial update, list, and immutable guard", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = pastDate(15000);

  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/devices/dev_pixel9`).set({
      userId: ALICE_UID,
      deviceName: "Pixel 9 Pro",
      manufacturer: "Google",
      androidVersion: "16",
      linkedFoldersCount: 1,
      lastSeenAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );

  await assertSucceeds(aliceDb.collection(`users/${ALICE_UID}/devices`).get());

  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/devices/dev_pixel9`).update({
      linkedFoldersCount: 3,
      lastSeenAt: pastDate(1000),
      updatedAt: pastDate(1000),
    })
  );

  // Reject createdAt mutation
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/devices/dev_pixel9`).update({
      createdAt: pastDate(500),
      updatedAt: pastDate(500),
    })
  );

  // Reject ghost field
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/devices/dev_ghost`).set({
      userId: ALICE_UID,
      deviceName: "Pixel",
      manufacturer: "Google",
      androidVersion: "16",
      linkedFoldersCount: 1,
      isAdmin: true,
      lastSeenAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );
});

test("Authenticated owner: CloudGame, CloudSaveFile, and SaveChunk atomic batch & validation bounds", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const created = pastDate(10000);

  // Atomic batch mirroring Kotlin repository upload flow (NO @DocumentId `id` field)
  const batch = aliceDb.batch();
  const gameRef = aliceDb.doc(`users/${ALICE_UID}/games/game_retro`);
  const saveRef = aliceDb.doc(`users/${ALICE_UID}/games/game_retro/saves/save_zelda`);
  const chunkRef = aliceDb.doc(`users/${ALICE_UID}/games/game_retro/saves/save_zelda/chunks/chunk_0`);

  batch.set(gameRef, {
    userId: ALICE_UID,
    gameTitle: "RetroArch",
    packageHint: "com.retroarch",
    folderLabel: "RetroArch / saves",
    category: "EMULATOR",
    saveCount: 1,
    totalBytes: 32768,
    lastSyncedDevice: "Pixel 9 Pro",
    lastSyncedAt: created,
    createdAt: created,
    updatedAt: created,
  });

  batch.set(saveRef, {
    userId: ALICE_UID,
    gameId: "game_retro",
    fileName: "minish_cap.srm",
    relativePath: "saves/minish_cap.srm",
    fileExtension: "srm",
    originalBytes: 32768,
    compressedBytes: 4210,
    sha256: VALID_SHA,
    chunkCount: 1,
    deviceId: "dev_pixel9",
    deviceName: "Pixel 9 Pro",
    syncNote: "Temple of Droplets clear",
    localModifiedAtMs: Date.now() - 30000,
    createdAt: created,
    updatedAt: created,
  });

  batch.set(chunkRef, {
    userId: ALICE_UID,
    saveId: "save_zelda",
    chunkIndex: 0,
    payloadBase64: "H4sIAAAAAAAAA0tMSk4BAB2N4w0EAAAA",
    createdAt: created,
  });

  await assertSucceeds(batch.commit());

  // Query alignment tests matching Kotlin repository
  await assertSucceeds(aliceDb.collection(`users/${ALICE_UID}/games`).get());
  await assertSucceeds(aliceDb.collection(`users/${ALICE_UID}/games/game_retro/saves`).get());
  await assertSucceeds(
    aliceDb.collection(`users/${ALICE_UID}/games/game_retro/saves/save_zelda/chunks`)
      .orderBy("chunkIndex")
      .get()
  );

  // Allow Drive-backed save metadata without Firestore chunks
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/games/game_retro/saves/save_drive`).set({
      userId: ALICE_UID,
      gameId: "game_retro",
      fileName: "emerald.sav",
      relativePath: "saves/emerald.sav",
      fileExtension: "sav",
      originalBytes: 32768,
      compressedBytes: 4096,
      sha256: VALID_SHA,
      chunkCount: 1,
      driveFileId: "1AbCdEfGhIjKlMnOpQrStUvWxYz",
      deviceId: "dev_pixel9",
      deviceName: "Pixel 9 Pro",
      localModifiedAtMs: Date.now() - 1000,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject oversized driveFileId
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/games/game_retro/saves/save_bad_drive`).set({
      userId: ALICE_UID,
      gameId: "game_retro",
      fileName: "emerald2.sav",
      relativePath: "saves/emerald2.sav",
      fileExtension: "sav",
      originalBytes: 32768,
      compressedBytes: 4096,
      sha256: VALID_SHA,
      chunkCount: 1,
      driveFileId: "x".repeat(300),
      deviceId: "dev_pixel9",
      deviceName: "Pixel 9 Pro",
      localModifiedAtMs: Date.now() - 1000,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject invalid SHA-256 checksum
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/games/game_retro/saves/save_bad_sha`).set({
      userId: ALICE_UID,
      gameId: "game_retro",
      fileName: "bad.sav",
      relativePath: "bad.sav",
      fileExtension: "sav",
      originalBytes: 128,
      compressedBytes: 64,
      sha256: "not-a-sha256",
      chunkCount: 1,
      deviceId: "dev_pixel9",
      deviceName: "Pixel 9 Pro",
      localModifiedAtMs: Date.now() - 1000,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject future timestamp
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/games/game_future`).set({
      userId: ALICE_UID,
      gameTitle: "Future Game",
      folderLabel: "Saves",
      category: "RPG",
      saveCount: 0,
      totalBytes: 0,
      lastSyncedDevice: "Pixel 9 Pro",
      lastSyncedAt: new Date(Date.now() + 60000),
      createdAt: new Date(Date.now() + 60000),
      updatedAt: new Date(Date.now() + 60000),
    })
  );

  // Reject @DocumentId `id` field in payload
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/games/game_with_id`).set({
      id: "game_with_id",
      userId: ALICE_UID,
      gameTitle: "Invalid",
      folderLabel: "Saves",
      category: "RPG",
      saveCount: 0,
      totalBytes: 0,
      lastSyncedDevice: "Pixel 9 Pro",
      lastSyncedAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Allow ANDROID and PC categories and partial category updates
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/games/game_android`).set({
      userId: ALICE_UID,
      gameTitle: "Android App Saves",
      folderLabel: "Android/data/com.example.game/files",
      category: "ANDROID",
      saveCount: 1,
      totalBytes: 512,
      lastSyncedDevice: "Pixel 9 Pro",
      lastSyncedAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/games/game_pc`).set({
      userId: ALICE_UID,
      gameTitle: "PC RPG Save",
      folderLabel: "My Games/PCGame",
      category: "PC",
      saveCount: 1,
      totalBytes: 1024,
      lastSyncedDevice: "Pixel 9 Pro",
      lastSyncedAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );
  await assertSucceeds(
    aliceDb.doc(`users/${ALICE_UID}/games/game_android`).update({
      category: "PC",
      updatedAt: pastDate(1000),
    })
  );

  // Reject invalid enum category
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/games/game_bad_cat`).set({
      userId: ALICE_UID,
      gameTitle: "Invalid",
      folderLabel: "Saves",
      category: "HACKED_CAT",
      saveCount: 0,
      totalBytes: 0,
      lastSyncedDevice: "Pixel 9 Pro",
      lastSyncedAt: created,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject orphaned save without parent game
  await assertFails(
    aliceDb.doc(`users/${ALICE_UID}/games/missing_game/saves/orphan_save`).set({
      userId: ALICE_UID,
      gameId: "missing_game",
      fileName: "orphan.sav",
      relativePath: "orphan.sav",
      fileExtension: "sav",
      originalBytes: 128,
      compressedBytes: 64,
      sha256: VALID_SHA,
      chunkCount: 1,
      deviceId: "dev_pixel9",
      deviceName: "Pixel 9 Pro",
      localModifiedAtMs: Date.now() - 1000,
      createdAt: created,
      updatedAt: created,
    })
  );

  // Reject chunk update (chunks are immutable)
  await assertFails(
    chunkRef.update({ payloadBase64: "TAMPERED" })
  );

  // Allow owner deletes
  await assertSucceeds(chunkRef.delete());
  await assertSucceeds(saveRef.delete());
  await assertSucceeds(gameRef.delete());
});
