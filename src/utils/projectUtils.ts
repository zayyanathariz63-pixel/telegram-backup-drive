import { PROJECT_ROOT_NAME, type ProjectFile } from '../data/projectFiles';

export interface FileTreeNode {
  name: string;
  path: string;
  type: 'folder' | 'file';
  children?: FileTreeNode[];
  file?: ProjectFile;
}

export interface GradlePluginEntry {
  id: string;
  version: string;
  scope: string;
}

export interface GradleDependencyEntry {
  configuration: string;
  coordinate: string;
  isPlatform: boolean;
}

export interface GradleSummary {
  rootProjectName: string;
  namespace: string;
  applicationId: string;
  compileSdk: string;
  minSdk: string;
  targetSdk: string;
  versionCode: string;
  versionName: string;
  composeEnabled: boolean;
  plugins: GradlePluginEntry[];
  dependencies: GradleDependencyEntry[];
}

export interface ManifestPermissionEntry {
  name: string;
  maxSdkVersion: string | null;
}

export interface ManifestSummary {
  label: string;
  allowBackup: string;
  theme: string;
  launcherActivity: string;
  permissions: ManifestPermissionEntry[];
}

export function buildFileTree(files: ProjectFile[]): FileTreeNode[] {
  const root: FileTreeNode[] = [];

  for (const file of files) {
    const parts = file.path.split('/');
    let currentList = root;
    let currentPath = '';

    for (let i = 0; i < parts.length; i++) {
      const part = parts[i];
      currentPath = currentPath ? `${currentPath}/${part}` : part;
      const isLast = i === parts.length - 1;

      if (isLast) {
        currentList.push({
          name: part,
          path: file.path,
          type: 'file',
          file,
        });
      } else {
        let folder = currentList.find(
          (node) => node.type === 'folder' && node.name === part
        );
        if (!folder) {
          folder = {
            name: part,
            path: currentPath,
            type: 'folder',
            children: [],
          };
          currentList.push(folder);
        }
        currentList = folder.children!;
      }
    }
  }

  return root;
}

export function collectFolderPaths(nodes: FileTreeNode[]): string[] {
  const paths: string[] = [];
  for (const node of nodes) {
    if (node.type === 'folder') {
      paths.push(node.path);
      if (node.children) {
        paths.push(...collectFolderPaths(node.children));
      }
    }
  }
  return paths;
}

export function filterProjectFiles(
  files: ProjectFile[],
  query: string
): ProjectFile[] {
  const normalized = query.trim().toLowerCase();
  if (!normalized) {
    return files;
  }
  return files.filter(
    (file) =>
      file.path.toLowerCase().includes(normalized) ||
      file.name.toLowerCase().includes(normalized) ||
      file.description.toLowerCase().includes(normalized) ||
      file.content.toLowerCase().includes(normalized)
  );
}

export function generateAsciiTree(
  files: ProjectFile[],
  rootName: string = PROJECT_ROOT_NAME
): string {
  const tree = buildFileTree(files);
  const lines: string[] = [`${rootName}/`];

  const renderNodes = (nodes: FileTreeNode[], prefix: string) => {
    nodes.forEach((node, index) => {
      const isLast = index === nodes.length - 1;
      const connector = isLast ? '└── ' : '├── ';
      const suffix = node.type === 'folder' ? '/' : '';
      lines.push(`${prefix}${connector}${node.name}${suffix}`);
      if (node.type === 'folder' && node.children) {
        const nextPrefix = prefix + (isLast ? '    ' : '│   ');
        renderNodes(node.children, nextPrefix);
      }
    });
  };

  renderNodes(tree, '');
  return lines.join('\n');
}

export function countLines(content: string): number {
  if (!content) return 0;
  const trimmedTrailing = content.endsWith('\n')
    ? content.slice(0, -1)
    : content;
  if (!trimmedTrailing) return 0;
  return trimmedTrailing.split('\n').length;
}

export function getByteLength(content: string): number {
  return new TextEncoder().encode(content).length;
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) {
    return `${bytes} B`;
  }
  const kb = bytes / 1024;
  return `${kb.toFixed(1).replace('.', ',')} KB`;
}

export function parseGradleSummary(files: ProjectFile[]): GradleSummary {
  const settings = files.find((f) => f.path === 'settings.gradle.kts')?.content ?? '';
  const rootBuild = files.find((f) => f.path === 'build.gradle.kts')?.content ?? '';
  const appBuild = files.find((f) => f.path === 'app/build.gradle.kts')?.content ?? '';

  const matchField = (source: string, pattern: RegExp, fallback = '—') => {
    const match = source.match(pattern);
    return match?.[1] ?? fallback;
  };

  const plugins: GradlePluginEntry[] = [];
  const rootPluginRegex = /id\("([^"]+)"\)\s+version\s+"([^"]+)"/g;
  let pluginMatch: RegExpExecArray | null;
  while ((pluginMatch = rootPluginRegex.exec(rootBuild)) !== null) {
    plugins.push({
      id: pluginMatch[1],
      version: pluginMatch[2],
      scope: 'root',
    });
  }

  const dependencies: GradleDependencyEntry[] = [];
  const depRegex = /^\s*(implementation|debugImplementation|ksp|kapt|testImplementation)\((platform\()?"([^"]+)"\)?\)/gm;
  let depMatch: RegExpExecArray | null;
  while ((depMatch = depRegex.exec(appBuild)) !== null) {
    dependencies.push({
      configuration: depMatch[1],
      isPlatform: Boolean(depMatch[2]),
      coordinate: depMatch[3],
    });
  }

  return {
    rootProjectName: matchField(settings, /rootProject\.name\s*=\s*"([^"]+)"/),
    namespace: matchField(appBuild, /namespace\s*=\s*"([^"]+)"/),
    applicationId: matchField(appBuild, /applicationId\s*=\s*"([^"]+)"/),
    compileSdk: matchField(appBuild, /compileSdk\s*=\s*(\d+)/),
    minSdk: matchField(appBuild, /minSdk\s*=\s*(\d+)/),
    targetSdk: matchField(appBuild, /targetSdk\s*=\s*(\d+)/),
    versionCode: matchField(appBuild, /versionCode\s*=\s*(\d+)/),
    versionName: matchField(appBuild, /versionName\s*=\s*"([^"]+)"/),
    composeEnabled: /buildFeatures\s*\{[^}]*\bcompose\s*=\s*true\b[^}]*\}/.test(appBuild),
    plugins,
    dependencies,
  };
}

export function parseManifestSummary(files: ProjectFile[]): ManifestSummary {
  const manifest =
    files.find((f) => f.path === 'app/src/main/AndroidManifest.xml')?.content ?? '';

  const permissions: ManifestPermissionEntry[] = [];
  const permTagRegex = /<uses-permission\s+([^>]+)\/>/g;
  let permMatch: RegExpExecArray | null;
  while ((permMatch = permTagRegex.exec(manifest)) !== null) {
    const attrs = permMatch[1];
    const name = attrs.match(/android:name="([^"]+)"/)?.[1];
    if (name) {
      const maxSdkVersion = attrs.match(/android:maxSdkVersion="([^"]+)"/)?.[1] ?? null;
      permissions.push({ name, maxSdkVersion });
    }
  }

  const label = manifest.match(/android:label="([^"]+)"/)?.[1] ?? '—';
  const allowBackup = manifest.match(/android:allowBackup="([^"]+)"/)?.[1] ?? '—';
  const theme = manifest.match(/android:theme="([^"]+)"/)?.[1] ?? '—';
  const launcherActivity =
    manifest.match(/<activity[^>]*android:name="([^"]+)"/)?.[1] ?? '—';

  return {
    label,
    allowBackup,
    theme,
    launcherActivity,
    permissions,
  };
}

// Pure-TypeScript STORE (uncompressed) ZIP archive creator using CRC-32.
const CRC32_TABLE = (() => {
  const table = new Uint32Array(256);
  for (let i = 0; i < 256; i++) {
    let c = i;
    for (let j = 0; j < 8; j++) {
      c = c & 1 ? 0xedb88320 ^ (c >>> 1) : c >>> 1;
    }
    table[i] = c >>> 0;
  }
  return table;
})();

export function computeCrc32(bytes: Uint8Array): number {
  let crc = 0xffffffff;
  for (let i = 0; i < bytes.length; i++) {
    crc = CRC32_TABLE[(crc ^ bytes[i]) & 0xff] ^ (crc >>> 8);
  }
  return (crc ^ 0xffffffff) >>> 0;
}

export function createZipArchive(
  files: Array<{ path: string; content: string }>,
  rootFolder: string = PROJECT_ROOT_NAME
): Uint8Array {
  const encoder = new TextEncoder();
  const localParts: Uint8Array[] = [];
  const centralParts: Uint8Array[] = [];
  let offset = 0;

  for (const file of files) {
    const entryPath = rootFolder ? `${rootFolder}/${file.path}` : file.path;
    const nameBytes = encoder.encode(entryPath);
    const dataBytes = encoder.encode(file.content);
    const crc = computeCrc32(dataBytes);
    const size = dataBytes.length;

    // Local file header (30 bytes + filename)
    const localHeader = new Uint8Array(30 + nameBytes.length);
    const lv = new DataView(localHeader.buffer);
    lv.setUint32(0, 0x04034b50, true); // Local file header signature
    lv.setUint16(4, 20, true); // Version needed to extract (2.0)
    lv.setUint16(6, 0x0800, true); // UTF-8 filename flag
    lv.setUint16(8, 0, true); // Compression method: STORE
    lv.setUint16(10, 0, true); // Mod time
    lv.setUint16(12, 0x5421, true); // Mod date
    lv.setUint32(14, crc, true);
    lv.setUint32(18, size, true);
    lv.setUint32(22, size, true);
    lv.setUint16(26, nameBytes.length, true);
    lv.setUint16(28, 0, true);
    localHeader.set(nameBytes, 30);

    localParts.push(localHeader, dataBytes);

    // Central directory header (46 bytes + filename)
    const centralHeader = new Uint8Array(46 + nameBytes.length);
    const cv = new DataView(centralHeader.buffer);
    cv.setUint32(0, 0x02014b50, true); // Central directory signature
    cv.setUint16(4, 20, true); // Version made by
    cv.setUint16(6, 20, true); // Version needed to extract
    cv.setUint16(8, 0x0800, true); // UTF-8 filename flag
    cv.setUint16(10, 0, true); // Compression method: STORE
    cv.setUint16(12, 0, true); // Mod time
    cv.setUint16(14, 0x5421, true); // Mod date
    cv.setUint32(16, crc, true);
    cv.setUint32(20, size, true);
    cv.setUint32(24, size, true);
    cv.setUint16(28, nameBytes.length, true);
    cv.setUint16(30, 0, true); // Extra field length
    cv.setUint16(32, 0, true); // File comment length
    cv.setUint16(34, 0, true); // Disk number start
    cv.setUint16(36, 0, true); // Internal attributes
    cv.setUint32(38, 0, true); // External attributes
    cv.setUint32(42, offset, true); // Relative offset of local header
    centralHeader.set(nameBytes, 46);

    centralParts.push(centralHeader);
    offset += localHeader.length + dataBytes.length;
  }

  const centralDirectoryOffset = offset;
  const centralDirectorySize = centralParts.reduce((sum, p) => sum + p.length, 0);

  // End of central directory record (22 bytes)
  const eocd = new Uint8Array(22);
  const ev = new DataView(eocd.buffer);
  ev.setUint32(0, 0x06054b50, true);
  ev.setUint16(4, 0, true);
  ev.setUint16(6, 0, true);
  ev.setUint16(8, files.length, true);
  ev.setUint16(10, files.length, true);
  ev.setUint32(12, centralDirectorySize, true);
  ev.setUint32(16, centralDirectoryOffset, true);
  ev.setUint16(20, 0, true);

  const totalLength = offset + centralDirectorySize + eocd.length;
  const result = new Uint8Array(totalLength);
  let cursor = 0;

  for (const part of localParts) {
    result.set(part, cursor);
    cursor += part.length;
  }
  for (const part of centralParts) {
    result.set(part, cursor);
    cursor += part.length;
  }
  result.set(eocd, cursor);

  return result;
}
