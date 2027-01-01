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

function listFilesRecursive(dir: string, baseDir: string = dir): string[] {
  const results: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const fullPath = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...listFilesRecursive(fullPath, baseDir));
    } else {
      results.push(path.relative(baseDir, fullPath).split(path.sep).join('/'));
    }
  }
  return results.sort();
}

test('PROJECT_FILES contains strictly all 9 files matching disk byte-for-byte with no extra files', () => {
  assert.equal(PROJECT_FILES.length, 9);

  const actualDiskFiles = listFilesRecursive(path.resolve(PROJECT_ROOT_NAME));
  const expectedFiles = PROJECT_FILES.map((f) => f.path).sort();
  assert.deepEqual(actualDiskFiles, expectedFiles);

  for (const file of PROJECT_FILES) {
    const diskPath = path.resolve(PROJECT_ROOT_NAME, file.path);
    assert.equal(fs.existsSync(diskPath), true, `Missing file on disk: ${diskPath}`);
    const diskContent = fs.readFileSync(diskPath, 'utf8');
    assert.equal(file.content, diskContent, `Content mismatch for ${file.path}`);
  }
});

test('buildFileTree creates exact nested structure for Android package path', () => {
  const tree = buildFileTree(PROJECT_FILES);
  const folderPaths = collectFolderPaths(tree);

  assert.deepEqual(folderPaths, [
    'app',
    'app/src',
    'app/src/main',
    'app/src/main/java',
    'app/src/main/java/id',
    'app/src/main/java/id/tmpa',
    'app/src/main/java/id/tmpa/telegramautobackup',
  ]);
});

test('filterProjectFiles matches filenames and file contents', () => {
  assert.equal(filterProjectFiles(PROJECT_FILES, '').length, 9);
  assert.deepEqual(
    filterProjectFiles(PROJECT_FILES, 'MediaScanner').map((f) => f.name),
    ['MediaScanner.kt']
  );
  assert.deepEqual(
    filterProjectFiles(PROJECT_FILES, 'TDLib').map((f) => f.name),
    ['README.md', 'MainActivity.kt']
  );
  assert.equal(filterProjectFiles(PROJECT_FILES, 'tidak-ada-xyz').length, 0);
});

test('generateAsciiTree outputs exact telegram-auto-backup layout', () => {
  const ascii = generateAsciiTree(PROJECT_FILES);
  assert.ok(ascii.startsWith('telegram-auto-backup/\n'));
  assert.ok(ascii.includes('├── README.md'));
  assert.ok(ascii.includes('├── settings.gradle.kts'));
  assert.ok(ascii.includes('├── build.gradle.kts'));
  assert.ok(ascii.includes('├── gradle.properties'));
  assert.ok(ascii.includes('└── app/'));
  assert.ok(ascii.includes('AndroidManifest.xml'));
  assert.ok(ascii.includes('MainActivity.kt'));
  assert.ok(ascii.includes('MediaItem.kt'));
  assert.ok(ascii.includes('MediaScanner.kt'));
});

test('countLines and formatBytes produce accurate values', () => {
  assert.equal(countLines('a\nb\nc\n'), 3);
  assert.equal(countLines('single'), 1);
  assert.equal(countLines(''), 0);
  assert.equal(formatBytes(512), '512 B');
  assert.equal(formatBytes(1536), '1,5 KB');
});

test('parseGradleSummary extracts real Android Gradle values', () => {
  const summary = parseGradleSummary(PROJECT_FILES);
  assert.equal(summary.rootProjectName, 'TelegramAutoBackup');
  assert.equal(summary.namespace, 'id.tmpa.telegramautobackup');
  assert.equal(summary.applicationId, 'id.tmpa.telegramautobackup');
  assert.equal(summary.compileSdk, '35');
  assert.equal(summary.minSdk, '26');
  assert.equal(summary.targetSdk, '35');
  assert.equal(summary.versionCode, '1');
  assert.equal(summary.versionName, '0.1.0');
  assert.equal(summary.composeEnabled, true);
  assert.equal(summary.plugins.length, 3);
  assert.equal(summary.dependencies.length, 12);
});

test('parseManifestSummary extracts permissions and launcher activity', () => {
  const summary = parseManifestSummary(PROJECT_FILES);
  assert.equal(summary.label, 'Telegram Auto Backup');
  assert.equal(summary.allowBackup, 'false');
  assert.equal(summary.launcherActivity, '.MainActivity');
  assert.equal(summary.permissions.length, 4);
  assert.equal(summary.permissions[2].name, 'android.permission.READ_EXTERNAL_STORAGE');
  assert.equal(summary.permissions[2].maxSdkVersion, '32');
});

test('computeCrc32 matches known vector and createZipArchive builds valid ZIP', () => {
  const encoder = new TextEncoder();
  assert.equal(computeCrc32(encoder.encode('123456789')), 0xcbf43926);

  const zipBytes = createZipArchive(
    PROJECT_FILES.map((f) => ({ path: f.path, content: f.content }))
  );
  const view = new DataView(zipBytes.buffer);

  // Starts with Local File Header signature PK\x03\x04
  assert.equal(view.getUint32(0, true), 0x04034b50);

  // Ends with End of Central Directory signature PK\x05\x06 and 9 entries
  const eocdOffset = zipBytes.length - 22;
  assert.equal(view.getUint32(eocdOffset, true), 0x06054b50);
  assert.equal(view.getUint16(eocdOffset + 8, true), 9);
  assert.equal(view.getUint16(eocdOffset + 10, true), 9);

  // Verify central directory contains every exact nested path
  const zipText = new TextDecoder().decode(zipBytes);
  for (const file of PROJECT_FILES) {
    assert.ok(
      zipText.includes(`${PROJECT_ROOT_NAME}/${file.path}`),
      `ZIP missing entry: ${PROJECT_ROOT_NAME}/${file.path}`
    );
  }
});

test('highlightLines preserves exact line count and handles block comments', () => {
  const scanner = PROJECT_FILES.find((f) => f.name === 'MediaScanner.kt')!;
  const lines = highlightLines(scanner.content, scanner.language);
  assert.equal(lines.length, countLines(scanner.content));
  // Line 7 is inside the KDoc block comment
  assert.equal(lines[6][0].type, 'comment');
  // In Kotlin, `id` in `package id.tmpa...` is plain, not a keyword
  const idTokenKt = lines[0].find((t) => t.value === 'id');
  assert.equal(idTokenKt?.type, 'plain');

  const rootGradle = PROJECT_FILES.find((f) => f.path === 'build.gradle.kts')!;
  const gradleLines = highlightLines(rootGradle.content, rootGradle.language);
  const idTokenGradle = gradleLines[1].find((t) => t.value === 'id');
  assert.equal(idTokenGradle?.type, 'keyword');
});
