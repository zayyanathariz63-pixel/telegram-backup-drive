import test from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { PROJECT_FILES, PROJECT_ROOT_NAME } from '../data/projectFiles';
import {
  buildFileTree,
  collectFolderPaths,
  filterProjectFiles,
  generateAsciiTree,
  countLines,
  formatBytes,
  parseGradleSummary,
  parseManifestSummary,
  computeCrc32,
  createZipArchive,
} from './projectUtils';
import { highlightLines } from './syntaxHighlight';

const BINARY_FILES = new Set(['gradle/wrapper/gradle-wrapper.jar']);

function listFilesRecursive(dir: string, baseDir: string = dir): string[] {
  const results: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const fullPath = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...listFilesRecursive(fullPath, baseDir));
    } else {
      const rel = path.relative(baseDir, fullPath).split(path.sep).join('/');
      if (!BINARY_FILES.has(rel)) {
        results.push(rel);
      }
    }
  }
  return results.sort();
}

test('PROJECT_FILES matches all text files on disk byte-for-byte', () => {
  const actualDiskFiles = listFilesRecursive(path.resolve(PROJECT_ROOT_NAME));
  const expectedFiles = PROJECT_FILES.map((f) => f.path).sort();
  assert.deepEqual(actualDiskFiles, expectedFiles);
  assert.ok(PROJECT_FILES.length >= 30);

  for (const file of PROJECT_FILES) {
    const diskPath = path.resolve(PROJECT_ROOT_NAME, file.path);
    assert.equal(fs.existsSync(diskPath), true, `Missing file on disk: ${diskPath}`);
    const diskContent = fs.readFileSync(diskPath, 'utf8');
    assert.equal(file.content, diskContent, `Content mismatch for ${file.path}`);
  }
});

test('buildFileTree creates nested structure including tdlib, security, data, work, scripts, and docs', () => {
  const tree = buildFileTree(PROJECT_FILES);
  const folderPaths = collectFolderPaths(tree);

  for (const expected of [
    'app',
    'app/src/main/java/id/tmpa/telegramautobackup',
    'app/src/main/java/id/tmpa/telegramautobackup/tdlib',
    'app/src/main/java/id/tmpa/telegramautobackup/security',
    'app/src/main/java/id/tmpa/telegramautobackup/data/db',
    'app/src/main/java/id/tmpa/telegramautobackup/work',
    'scripts',
    'docs',
    'gradle/wrapper',
  ]) {
    assert.ok(folderPaths.includes(expected), `Missing folder in tree: ${expected}`);
  }
});

test('filterProjectFiles matches filenames and file contents', () => {
  assert.equal(filterProjectFiles(PROJECT_FILES, '').length, PROJECT_FILES.length);
  const tdlibMatches = filterProjectFiles(PROJECT_FILES, 'TdClientManager');
  assert.ok(tdlibMatches.some((f) => f.name === 'TdClientManager.kt'));
  assert.equal(filterProjectFiles(PROJECT_FILES, 'tidak-ada-xyz-999').length, 0);
});

test('generateAsciiTree outputs telegram-auto-backup layout with TDLib and wrapper files', () => {
  const ascii = generateAsciiTree(PROJECT_FILES);
  assert.ok(ascii.startsWith('telegram-auto-backup/\n'));
  assert.ok(ascii.includes('README.md'));
  assert.ok(ascii.includes('TdClientManager.kt'));
  assert.ok(ascii.includes('MediaScanner.kt'));
  assert.ok(ascii.includes('build-tdlib-arm64.sh'));
  assert.ok(ascii.includes('gradlew'));
});

test('countLines and formatBytes produce accurate values', () => {
  assert.equal(countLines('a\nb\nc\n'), 3);
  assert.equal(countLines('single'), 1);
  assert.equal(countLines(''), 0);
  assert.equal(formatBytes(512), '512 B');
  assert.equal(formatBytes(1536), '1,5 KB');
});

test('parseGradleSummary extracts real Android Gradle + KSP values', () => {
  const summary = parseGradleSummary(PROJECT_FILES);
  assert.equal(summary.rootProjectName, 'TelegramAutoBackup');
  assert.equal(summary.namespace, 'id.tmpa.telegramautobackup');
  assert.equal(summary.applicationId, 'id.tmpa.telegramautobackup.migration');
  assert.equal(summary.compileSdk, '35');
  assert.equal(summary.minSdk, '26');
  assert.equal(summary.targetSdk, '35');
  assert.equal(summary.versionCode, '4');
  assert.equal(summary.versionName, '0.2.2');
  assert.equal(summary.composeEnabled, true);
  assert.ok(summary.plugins.some((p) => p.id === 'com.google.devtools.ksp'));
  assert.ok(
    summary.dependencies.some(
      (d) => d.configuration === 'ksp' && d.coordinate === 'androidx.room:room-compiler:2.6.1'
    )
  );
  assert.ok(
    summary.dependencies.some((d) => d.coordinate === 'androidx.annotation:annotation:1.9.1')
  );
});

test('parseManifestSummary extracts Android 13+/14+ media and dataSync permissions', () => {
  const summary = parseManifestSummary(PROJECT_FILES);
  assert.equal(summary.label, '@string/app_name');
  assert.equal(summary.allowBackup, 'false');
  assert.equal(summary.launcherActivity, '.MainActivity');
  const names = summary.permissions.map((p) => p.name);
  for (const required of [
    'android.permission.INTERNET',
    'android.permission.ACCESS_NETWORK_STATE',
    'android.permission.READ_MEDIA_IMAGES',
    'android.permission.READ_MEDIA_VIDEO',
    'android.permission.READ_MEDIA_AUDIO',
    'android.permission.READ_MEDIA_VISUAL_USER_SELECTED',
    'android.permission.READ_EXTERNAL_STORAGE',
    'android.permission.POST_NOTIFICATIONS',
    'android.permission.FOREGROUND_SERVICE',
    'android.permission.FOREGROUND_SERVICE_DATA_SYNC',
  ]) {
    assert.ok(names.includes(required), `Missing permission: ${required}`);
  }
  const legacy = summary.permissions.find(
    (p) => p.name === 'android.permission.READ_EXTERNAL_STORAGE'
  );
  assert.equal(legacy?.maxSdkVersion, '32');
});

test('computeCrc32 matches known vector and createZipArchive builds valid ZIP', () => {
  const encoder = new TextEncoder();
  assert.equal(computeCrc32(encoder.encode('123456789')), 0xcbf43926);

  const zipBytes = createZipArchive(
    PROJECT_FILES.map((f) => ({ path: f.path, content: f.content }))
  );
  const view = new DataView(zipBytes.buffer);

  assert.equal(view.getUint32(0, true), 0x04034b50);

  const eocdOffset = zipBytes.length - 22;
  assert.equal(view.getUint32(eocdOffset, true), 0x06054b50);
  assert.equal(view.getUint16(eocdOffset + 8, true), PROJECT_FILES.length);
  assert.equal(view.getUint16(eocdOffset + 10, true), PROJECT_FILES.length);

  const zipText = new TextDecoder().decode(zipBytes);
  for (const file of PROJECT_FILES) {
    assert.ok(
      zipText.includes(`${PROJECT_ROOT_NAME}/${file.path}`),
      `ZIP missing entry: ${PROJECT_ROOT_NAME}/${file.path}`
    );
  }
});

test('highlightLines preserves exact line count across Kotlin, Gradle, and Shell files', () => {
  const scanner = PROJECT_FILES.find((f) => f.name === 'MediaScanner.kt')!;
  const lines = highlightLines(scanner.content, scanner.language);
  assert.equal(lines.length, countLines(scanner.content));
  const idTokenKt = lines[0].find((t) => t.value === 'id');
  assert.equal(idTokenKt?.type, 'plain');

  const rootGradle = PROJECT_FILES.find((f) => f.path === 'build.gradle.kts')!;
  const gradleLines = highlightLines(rootGradle.content, rootGradle.language);
  const idTokenGradle = gradleLines[1].find((t) => t.value === 'id');
  assert.equal(idTokenGradle?.type, 'keyword');

  const buildSh = PROJECT_FILES.find((f) => f.path === 'scripts/build-tdlib-arm64.sh')!;
  const shLines = highlightLines(buildSh.content, buildSh.language);
  assert.equal(shLines.length, countLines(buildSh.content));
});

test('Smart Backup Engine invariants are enforced across Kotlin sources', () => {
  const byPath = (rel: string) => {
    const file = PROJECT_FILES.find((f) => f.path === rel);
    assert.ok(file, `Missing file: ${rel}`);
    return file.content;
  };

  const appDb = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/AppDatabase.kt');
  assert.ok(appDb.includes('version = 4'));
  assert.ok(appDb.includes('MIGRATION_1_2'));
  assert.ok(appDb.includes('MIGRATION_2_3'));
  assert.ok(appDb.includes('MIGRATION_3_4'));
  assert.ok(appDb.includes('imported_recovery_references'));
  assert.ok(!appDb.includes('fallbackToDestructiveMigration'));

  const dao = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/UploadQueueDao.kt');
  assert.ok(dao.includes('OnConflictStrategy.IGNORE'));
  assert.ok(dao.includes('getNextPending()'));
  assert.ok(dao.includes('getNextRetryableFailed('));
  assert.ok(dao.includes('deferToPending('));
  assert.ok(dao.includes('markFailedWithBackoff('));

  const scheduler = byPath('app/src/main/java/id/tmpa/telegramautobackup/work/BackupScheduler.kt');
  assert.ok(scheduler.includes('SCAN_PERIODIC_WORK_NAME'));
  assert.ok(scheduler.includes('UPLOAD_CONTINUATION_WORK_NAME'));
  assert.ok(scheduler.includes('UPLOAD_RETRY_WORK_NAME'));
  const scanBlock = scheduler.slice(
    scheduler.indexOf('fun syncScanSchedule'),
    scheduler.indexOf('fun syncUploadSchedule')
  );
  assert.ok(!scanBlock.includes('setConstraints('), 'Offline scanner must have zero network constraints');

  const tdClient = byPath('app/src/main/java/id/tmpa/telegramautobackup/tdlib/TdClientManager.kt');
  assert.ok(tdClient.includes('checkMessageStatus('));
  assert.ok(tdClient.includes('TdApi.GetMessageLocally'));
  assert.ok(tdClient.includes('TdApi.GetMessage('));
  assert.ok(tdClient.includes('TdTimeoutWithMessageException'));

  const worker = byPath('app/src/main/java/id/tmpa/telegramautobackup/work/MediaBackupWorker.kt');
  assert.ok(!worker.includes('MAX_ITEMS_PER_RUN = 15'));
  assert.ok(worker.includes('enqueueContinuationUpload('));
  assert.ok(worker.includes('uploadMutex'));
  assert.ok(worker.includes('FLOOD_WAIT'));
  assert.ok(worker.includes('NonCancellable'));

  const manifest = byPath('app/src/main/AndroidManifest.xml');
  assert.ok(manifest.includes('RECEIVE_BOOT_COMPLETED'));
  assert.ok(manifest.includes('BootCompletedReceiver'));

  assert.ok(byPath('app/src/test/java/id/tmpa/telegramautobackup/SmartBackupPolicyTest.kt').includes('parsesFloodWaitFromTelegramAndRespectsBuffer'));
});

test('Data Migration and strict persistent signing invariants are enforced', () => {
  const byPath = (rel: string) => {
    const file = PROJECT_FILES.find((f) => f.path === rel);
    assert.ok(file, `Missing file: ${rel}`);
    return file.content;
  };

  const archiveFormat = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/migration/BackupArchiveFormat.kt');
  assert.ok(archiveFormat.includes('sha256Hex('));
  assert.ok(archiveFormat.includes('isSafeEntryPath('));
  assert.ok(archiveFormat.includes('decideMergeAction('));
  assert.ok(archiveFormat.includes('tdlibSessionIncluded'));

  const backupManager = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/migration/AppBackupManager.kt');
  assert.ok(backupManager.includes('VACUUM INTO'));
  assert.ok(backupManager.includes('withTransaction'));
  assert.ok(backupManager.includes('promoteToUploadedByDedupKey'));
  assert.ok(backupManager.includes('readAndVerifyArchive'));
  assert.ok(backupManager.includes('entry.isDirectory'));
  assert.ok(backupManager.includes('entries.containsKey(name)'));

  const mainActivity = byPath('app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt');
  assert.ok(mainActivity.includes('ActivityResultContracts.CreateDocument("application/zip")'));
  assert.ok(mainActivity.includes('ActivityResultContracts.OpenDocument()'));
  assert.ok(mainActivity.includes('DataMigrationSettingsCard'));
  assert.ok(mainActivity.includes('BuildConfig.PERSISTENT_SIGNING_CONFIGURED'));

  const appGradle = byPath('app/build.gradle.kts');
  assert.ok(appGradle.includes('throw GradleException('));
  assert.ok(appGradle.includes('PERSISTENT_SIGNING_CONFIGURED'));
  assert.ok(appGradle.includes('ANDROID_KEYSTORE_PATH'));
  assert.ok(appGradle.includes('ANDROID_KEYSTORE_PASSWORD'));
  assert.ok(appGradle.includes('ANDROID_KEY_ALIAS'));
  assert.ok(appGradle.includes('ANDROID_KEY_PASSWORD'));

  const workflowDisk = fs.readFileSync(path.resolve('.github/workflows/build-android-debug.yml'), 'utf8');
  assert.ok(workflowDisk.includes('EXPECTED_VERSION_CODE: "4"'));
  assert.ok(workflowDisk.includes('EXPECTED_APPLICATION_ID: "id.tmpa.telegramautobackup.migration"'));
  assert.ok(workflowDisk.includes('ANDROID_SIGNING_KEYSTORE_BASE64'));
  assert.ok(workflowDisk.includes('apksigner'));
  assert.ok(workflowDisk.includes('ACTUAL_SHA256'));
  assert.ok(workflowDisk.includes('EXPECTED_CERT_SHA256'));
  assert.ok(workflowDisk.includes('persistent_keystore_used'));
  assert.ok(workflowDisk.includes('set -euo pipefail'));

  assert.ok(byPath('app/src/test/java/id/tmpa/telegramautobackup/BackupArchiveFormatTest.kt').includes('decideMergeAction_neverDowngradesUploadedAndPromotesLocalWhenIncomingUploaded'));
});

test('Recovery Center invariants are enforced without breaking existing migration/signing config', () => {
  const byPath = (rel: string) => {
    const file = PROJECT_FILES.find((f) => f.path === rel);
    assert.ok(file, `Missing file: ${rel}`);
    return file.content;
  };

  const models = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/recovery/RecoveryJsonModels.kt');
  assert.ok(models.includes('RecoveryJsonParser'));
  assert.ok(models.includes('DisplayedSizeParser'));
  assert.ok(models.includes('RecoveryMatchPlanner'));
  assert.ok(models.includes('evaluateAgainstStoredReferences('));
  assert.ok(models.includes('UNCERTAIN("uncertain")'));
  assert.ok(models.includes('MATCHED_UPLOADED'));
  assert.ok(models.includes('NEEDS_REVIEW'));
  assert.ok(models.includes('AMBIGUOUS'));
  assert.ok(models.includes('SIZE_MISMATCH'));
  assert.ok(models.includes('NOT_FOUND'));
  assert.ok(!models.includes('android.net.'), 'Recovery JSON/matching logic must stay pure & offline');

  const refEntity = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/RecoveryReferenceEntity.kt');
  assert.ok(refEntity.includes('imported_recovery_references'));
  assert.ok(refEntity.includes('isSizeEstimated'));
  assert.ok(refEntity.includes('displayedSize'));
  assert.ok(refEntity.includes('screenshot'));
  assert.ok(refEntity.includes('isPossibleDuplicate'));

  const scanRepo = byPath('app/src/main/java/id/tmpa/telegramautobackup/work/MediaScanRepository.kt');
  assert.ok(scanRepo.includes('recoveryReferenceDao().getAll()'));
  assert.ok(scanRepo.includes('evaluateAgainstStoredReferences('));

  const manager = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/recovery/RecoveryCenterManager.kt');
  assert.ok(manager.includes('preparePreview('));
  assert.ok(manager.includes('preparePreviewFromText('));
  assert.ok(manager.includes('confirmRecovery('));
  assert.ok(manager.includes('database.withTransaction'));
  assert.ok(manager.includes('recoveryReferenceDao()'));
  assert.ok(manager.includes('markRecoveredUploadedIfSafe('));
  assert.ok(!manager.includes('.delete('), 'Recovery must never delete local files');
  assert.ok(!manager.includes('contentResolver.delete'), 'Recovery must never delete MediaStore rows');

  const dao = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/UploadQueueDao.kt');
  assert.ok(dao.includes("status NOT IN ('UPLOADED', 'UPLOADING')"));

  const mainActivity = byPath('app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt');
  assert.ok(mainActivity.includes('telegram-backup-$stamp.zip'));
  assert.ok(mainActivity.includes('Download File Cadangan'));
  assert.ok(mainActivity.includes('Impor Daftar Media JSON'));
  assert.ok(mainActivity.includes('Tempel JSON Langsung'));
  assert.ok(mainActivity.includes('Pratinjau JSON'));
  assert.ok(mainActivity.includes('Konfirmasi Pemulihan'));
  assert.ok(mainActivity.includes('Batalkan'));
  assert.ok(mainActivity.includes('Preview Pemulihan'));
  assert.ok(mainActivity.includes('NEEDS_REVIEW'));
  assert.ok(mainActivity.includes('Recovery Center'));

  const unitTest = byPath('app/src/test/java/id/tmpa/telegramautobackup/RecoveryJsonMatchingTest.kt');
  assert.ok(unitTest.includes('parseClaudeUncertainSampleWithEmptyFiles_succeedsAndPreservesMetadata'));
  assert.ok(unitTest.includes('displayedSizeParser_handlesKbMbGbAndCommaDecimals'));
  assert.ok(unitTest.includes('parseRepeatedFileNamesAndTruncatedNames_keepsBothDistinctAndFlagsNeedsReview'));
  assert.ok(unitTest.includes('evaluateAgainstStoredReferences_distinguishesExactAndNeedsReview'));
});

test('Smart Parallel Upload invariants are enforced across policy, DAO, TDLib, worker, UI, and tests', () => {
  const byPath = (rel: string) => {
    const file = PROJECT_FILES.find((f) => f.path === rel);
    assert.ok(file, `Missing file: ${rel}`);
    return file.content;
  };

  const statusEnum = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/UploadStatus.kt');
  assert.ok(statusEnum.includes('RETRY'));

  const policy = byPath('app/src/main/java/id/tmpa/telegramautobackup/domain/SmartBackupPolicy.kt');
  assert.ok(policy.includes('MAX_PARALLEL_UPLOADS = 2'));
  assert.ok(policy.includes('sortByLargestByteSizeFirst('));
  assert.ok(policy.includes('resolveFailureStatus('));
  assert.ok(policy.includes('data class ActiveUploadProgress('));

  const dao = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/UploadQueueDao.kt');
  assert.ok(dao.includes('CASE WHEN sizeBytes > 0 THEN 0 ELSE 1 END ASC'));
  assert.ok(dao.includes('sizeBytes DESC'));
  assert.ok(dao.includes('claimForUploadAtomic('));
  assert.ok(dao.includes('claimNextEligibleForUpload('));
  assert.ok(dao.includes("WHERE id = :id\n          AND status IN ('PENDING', 'RETRY', 'FAILED')"));
  assert.ok(dao.includes('resetSingleUploadingToPending('));
  assert.ok(dao.includes('markRetryOrFailedWithBackoff('));

  const tdClient = byPath('app/src/main/java/id/tmpa/telegramautobackup/tdlib/TdClientManager.kt');
  assert.ok(tdClient.includes('accountMutex.withLock'));
  assert.ok(tdClient.includes('fileIdToMessageId.remove(tdFileId, localMessageId)'));
  assert.ok(tdClient.includes('pendingByMessageId.remove(localMessageId, pending)'));

  const worker = byPath('app/src/main/java/id/tmpa/telegramautobackup/work/MediaBackupWorker.kt');
  assert.ok(worker.includes('MAX_CONCURRENCY = SmartBackupPolicy.MAX_PARALLEL_UPLOADS'));
  assert.ok(worker.includes('supervisorScope'));
  assert.ok(worker.includes('Channel<SlotOutcome>'));
  assert.ok(worker.includes('claimNextEligibleForUpload('));
  assert.ok(worker.includes('resetSingleUploadingToPending('));
  assert.ok(worker.includes('activeUploads: StateFlow<List<ActiveUploadProgress>>'));
  assert.ok(!worker.includes('dao.resetStuckUploading(System.currentTimeMillis())'), 'Slots must never globally reset other active uploads');

  const mainActivity = byPath('app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt');
  assert.ok(mainActivity.includes('activeUploads by viewModel.activeUploads.collectAsStateWithLifecycle()'));
  assert.ok(mainActivity.includes('Upload aktif: ${activeUploads.size}/${MediaBackupWorker.MAX_CONCURRENCY}'));
  assert.ok(mainActivity.includes('CountColumn("Retry", counts.retry)'));
  assert.ok(mainActivity.includes('ukuran tidak diketahui'));

  const testFile = byPath('app/src/test/java/id/tmpa/telegramautobackup/SmartParallelUploadTest.kt');
  assert.ok(testFile.includes('scenario1And2_sortsTenVariedFilesLargestFirstAndPicksTopTwo'));
  assert.ok(testFile.includes('scenario3And4And10_neverExceedsTwoConcurrentRefillsImmediatelyAndProcessesAll'));
  assert.ok(testFile.includes('scenario5_singleFileFailureDoesNotBlockOtherSlotAndUsesRetryThenFailed'));
  assert.ok(testFile.includes('scenario6_networkDisconnectDefersBothActiveWithoutRetryPenaltyAndResumes'));
  assert.ok(testFile.includes('scenario7_processRestartRecoversStuckUploadingKeepingTdLocalMessageId'));
  assert.ok(testFile.includes('scenario8_uploadedItemsAreNeverReUploaded'));
  assert.ok(testFile.includes('scenario9_atomicClaimPreventsTwoWorkersFromClaimingSameFile'));
});

test('Universal File Backup invariants cover MediaStore Files, SAF, TDLib Document, Room v4, and tests', () => {
  const byPath = (rel: string) => {
    const file = PROJECT_FILES.find((f) => f.path === rel);
    assert.ok(file, `Missing file: ${rel}`);
    return file.content;
  };

  const manifest = byPath('app/src/main/AndroidManifest.xml');
  assert.ok(manifest.includes('android.permission.READ_MEDIA_AUDIO'));
  assert.ok(manifest.includes('android.permission.MANAGE_EXTERNAL_STORAGE'), 'Must declare optional All Files Access for automatic non-media backup');

  const permissionHelper = byPath('app/src/main/java/id/tmpa/telegramautobackup/MediaPermissionHelper.kt');
  assert.ok(permissionHelper.includes('fun hasAllFilesAccess('));
  assert.ok(permissionHelper.includes('Environment.isExternalStorageManager()'));
  assert.ok(permissionHelper.includes('ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION'));
  assert.ok(permissionHelper.includes('ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION'));

  const classifier = byPath('app/src/main/java/id/tmpa/telegramautobackup/domain/UniversalFileClassifier.kt');
  for (const ext of ['pdf', 'docx', 'pptx', 'xlsx', 'zip', 'rar', '7z', 'mp3', 'wav', 'flac', 'apk', 'aab', 'json', 'xml', 'html', 'css', 'js', 'sql', 'heic', 'gif', 'mkv', 'avi', 'webm']) {
    assert.ok(classifier.includes(`"${ext}"`), `Missing extension mapping: ${ext}`);
  }
  assert.ok(classifier.includes('SOURCE_ALL_FILES'));
  assert.ok(classifier.includes('normalizeRelativeSignature('));
  assert.ok(classifier.includes('sanitizeStagingFileName('));
  assert.ok(classifier.includes('useLegacyMediaStoreFormula'));
  assert.ok(classifier.includes('isLikelyUnsupportedTelegramFormatError('));

  const entity = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/db/UploadQueueEntity.kt');
  assert.ok(entity.includes('fileExtension'));
  assert.ok(entity.includes('sourceType'));
  assert.ok(entity.includes('lastModifiedSeconds'));

  const scanner = byPath('app/src/main/java/id/tmpa/telegramautobackup/MediaScanner.kt');
  assert.ok(scanner.includes('MediaStore.Audio.Media.EXTERNAL_CONTENT_URI'));
  assert.ok(scanner.includes('MediaStore.Files.getContentUri("external")'));
  assert.ok(scanner.includes('SharedStorageFileScanner.scanSharedStorage('));

  const sharedScanner = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/SharedStorageFileScanner.kt');
  assert.ok(sharedScanner.includes('SOURCE_ALL_FILES'));
  assert.ok(sharedScanner.includes('alreadySeenSignatures'));
  assert.ok(sharedScanner.includes('isIrrelevantOrTempPath('));
  assert.ok(sharedScanner.includes('canonicalPath'));

  const safScanner = byPath('app/src/main/java/id/tmpa/telegramautobackup/data/SafFileScanner.kt');
  assert.ok(safScanner.includes('DocumentsContract.buildChildDocumentsUriUsingTree'));
  assert.ok(safScanner.includes('scanSingleDocumentUri('));

  const tdClient = byPath('app/src/main/java/id/tmpa/telegramautobackup/tdlib/TdClientManager.kt');
  assert.ok(tdClient.includes('fun uploadDocumentToSavedMessages('));
  assert.ok(tdClient.includes('TdApi.InputDocument()'));
  assert.ok(tdClient.includes('TdApi.InputMessageDocument()'));
  assert.ok(tdClient.includes('disableContentTypeDetection = true'));
  assert.ok(tdClient.includes('is TdApi.MessageDocument ->'));

  const helper = byPath('app/src/main/java/id/tmpa/telegramautobackup/tdlib/MediaUploadFileHelper.kt');
  assert.ok(helper.includes('sanitizeStagingFileName(displayName)'));
  assert.ok(helper.includes('uri.scheme.equals("file"'));

  const worker = byPath('app/src/main/java/id/tmpa/telegramautobackup/work/MediaBackupWorker.kt');
  assert.ok(worker.includes('chooseUploadRoute('));
  assert.ok(worker.includes('uploadDocumentToSavedMessages('));
  assert.ok(worker.includes('isLikelyUnsupportedTelegramFormatError('));

  const mainActivity = byPath('app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt');
  assert.ok(mainActivity.includes('ActivityResultContracts.OpenDocumentTree()'));
  assert.ok(mainActivity.includes('ActivityResultContracts.OpenMultipleDocuments()'));
  assert.ok(mainActivity.includes('arrayOf("*/*")'));
  assert.ok(mainActivity.includes('Izinkan Akses Semua File'));
  assert.ok(mainActivity.includes('allFilesSettingsLauncher'));

  const universalTest = byPath('app/src/test/java/id/tmpa/telegramautobackup/UniversalFileBackupTest.kt');
  assert.ok(universalTest.includes('classifiesAllRequiredFormatsAndRoutesCorrectly'));
  assert.ok(universalTest.includes('handlesFilesWithoutExtensionAndPreservesOriginalName'));
  assert.ok(universalTest.includes('deduplicationDistinguishesSameNameWithDifferentSizesAndPreservesLegacyFormula'));
  assert.ok(universalTest.includes('normalizesSignaturesAcrossMediaStoreAndAllFilesScanner'));
  assert.ok(universalTest.includes('allFilesSourceRoutesImagesAsDocumentToPreserveOriginalFile'));
});

