import { useMemo, useState } from 'react';
import { Check, Copy } from 'lucide-react';
import { type ProjectFile } from '../data/projectFiles';
import {
  generateAsciiTree,
  parseGradleSummary,
  parseManifestSummary,
} from '../utils/projectUtils';

interface StructureOverviewProps {
  files: ProjectFile[];
  onOpenFile: (path: string) => void;
}

export function StructureOverview({ files, onOpenFile }: StructureOverviewProps) {
  const [treeCopied, setTreeCopied] = useState(false);

  const asciiTree = useMemo(() => generateAsciiTree(files), [files]);
  const gradle = useMemo(() => parseGradleSummary(files), [files]);
  const manifest = useMemo(() => parseManifestSummary(files), [files]);

  const handleCopyTree = async () => {
    try {
      await navigator.clipboard.writeText(asciiTree);
    } catch {
      const textarea = document.createElement('textarea');
      textarea.value = asciiTree;
      textarea.style.position = 'fixed';
      textarea.style.opacity = '0';
      document.body.appendChild(textarea);
      textarea.select();
      document.execCommand('copy');
      document.body.removeChild(textarea);
    }
    setTreeCopied(true);
    window.setTimeout(() => setTreeCopied(false), 2000);
  };

  return (
    <div className="mx-auto w-full max-w-5xl space-y-8 px-5 py-8 sm:px-8">
      <div>
        <h1 className="text-2xl font-bold tracking-tight text-slate-900">
          Struktur & Konfigurasi Proyek
        </h1>
        <p className="mt-1.5 text-sm text-slate-600">
          Ringkasan seluruh file Android Telegram Auto Backup dengan integrasi TDLib resmi (arm64-v8a), konfigurasi Gradle/KSP, dan izin Manifest yang terbaca langsung dari kode sumber.
        </p>
      </div>

      <section className="rounded-lg border border-slate-200 bg-white">
        <div className="flex items-center justify-between gap-4 border-b border-slate-200 px-5 py-3.5">
          <div>
            <h2 className="text-sm font-semibold text-slate-900">
              Pohon Direktori
            </h2>
            <p className="mt-0.5 text-xs text-slate-500">
              {files.length} file teks tersimpan pada direktori telegram-auto-backup/ (ditambah binary gradle-wrapper.jar)
            </p>
          </div>
          <button
            type="button"
            onClick={handleCopyTree}
            className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 transition-colors hover:bg-slate-50 whitespace-nowrap shrink-0"
          >
            {treeCopied ? (
              <>
                <Check className="h-3.5 w-3.5 text-teal-600" aria-hidden="true" />
                <span>Disalin</span>
              </>
            ) : (
              <>
                <Copy className="h-3.5 w-3.5 text-slate-500" aria-hidden="true" />
                <span>Salin struktur</span>
              </>
            )}
          </button>
        </div>
        <pre className="overflow-x-auto px-5 py-4 font-mono text-[13px] leading-6 text-slate-800">
          {asciiTree}
        </pre>
      </section>

      <section className="grid gap-6 md:grid-cols-2">
        <div className="rounded-lg border border-slate-200 bg-white">
          <div className="flex items-center justify-between border-b border-slate-200 px-5 py-3.5">
            <h2 className="text-sm font-semibold text-slate-900">
              Konfigurasi Aplikasi
            </h2>
            <button
              type="button"
              onClick={() => onOpenFile('app/build.gradle.kts')}
              className="text-xs font-medium text-teal-700 hover:underline whitespace-nowrap"
            >
              Buka build.gradle.kts
            </button>
          </div>
          <dl className="divide-y divide-slate-100 text-[13px]">
            {[
              ['Nama Root Project', gradle.rootProjectName],
              ['Namespace / Application ID', gradle.applicationId],
              ['Versi Aplikasi', `${gradle.versionName} (code ${gradle.versionCode})`],
              ['Compile SDK / Target SDK', `${gradle.compileSdk} / ${gradle.targetSdk}`],
              ['Min SDK', gradle.minSdk],
              ['Jetpack Compose', gradle.composeEnabled ? 'Aktif' : 'Nonaktif'],
            ].map(([label, value]) => (
              <div
                key={label}
                className="flex items-center justify-between gap-4 px-5 py-2.5"
              >
                <dt className="text-slate-500">{label}</dt>
                <dd className="font-mono text-xs font-medium text-slate-900 tabular-nums text-right">
                  {value}
                </dd>
              </div>
            ))}
          </dl>
        </div>

        <div className="rounded-lg border border-slate-200 bg-white">
          <div className="flex items-center justify-between border-b border-slate-200 px-5 py-3.5">
            <h2 className="text-sm font-semibold text-slate-900">
              AndroidManifest & Izin
            </h2>
            <button
              type="button"
              onClick={() => onOpenFile('app/src/main/AndroidManifest.xml')}
              className="text-xs font-medium text-teal-700 hover:underline whitespace-nowrap"
            >
              Buka Manifest
            </button>
          </div>
          <dl className="divide-y divide-slate-100 text-[13px]">
            <div className="flex items-center justify-between gap-4 px-5 py-2.5">
              <dt className="text-slate-500">Label Aplikasi</dt>
              <dd className="font-medium text-slate-900">{manifest.label}</dd>
            </div>
            <div className="flex items-center justify-between gap-4 px-5 py-2.5">
              <dt className="text-slate-500">Activity Utama</dt>
              <dd className="font-mono text-xs font-medium text-slate-900">
                {manifest.launcherActivity}
              </dd>
            </div>
            <div className="flex items-center justify-between gap-4 px-5 py-2.5">
              <dt className="text-slate-500">allowBackup</dt>
              <dd className="font-mono text-xs font-medium text-slate-900">
                {manifest.allowBackup}
              </dd>
            </div>
            {manifest.permissions.map((perm) => (
              <div
                key={perm.name}
                className="flex flex-wrap items-center justify-between gap-2 px-5 py-2.5"
              >
                <dt className="font-mono text-xs text-slate-700 break-all">
                  {perm.name}
                </dt>
                <dd className="text-xs text-slate-500 tabular-nums whitespace-nowrap">
                  {perm.maxSdkVersion
                    ? `maxSdk ${perm.maxSdkVersion}`
                    : 'Semua SDK relevan'}
                </dd>
              </div>
            ))}
          </dl>
        </div>
      </section>

      <section className="rounded-lg border border-slate-200 bg-white">
        <div className="border-b border-slate-200 px-5 py-3.5">
          <h2 className="text-sm font-semibold text-slate-900">
            Plugin & Dependensi Gradle
          </h2>
          <p className="mt-0.5 text-xs text-slate-500">
            Seluruh plugin dan dependensi dibaca langsung tanpa modifikasi dari build.gradle.kts dan app/build.gradle.kts.
          </p>
        </div>

        <div className="overflow-x-auto">
          <table className="w-full border-collapse text-left text-[13px]">
            <thead>
              <tr className="border-b border-slate-200 bg-slate-50 text-xs font-medium text-slate-500">
                <th className="px-5 py-2.5">Konfigurasi</th>
                <th className="px-5 py-2.5">Koordinat / Plugin ID</th>
                <th className="px-5 py-2.5 text-right">Cakupan</th>
              </tr>
            </thead>
            <tbody className="divide-y divide-slate-100">
              {gradle.plugins.map((plugin) => (
                <tr key={plugin.id} className="hover:bg-slate-50/70">
                  <td className="px-5 py-2.5 font-mono text-xs text-teal-700">
                    plugin
                  </td>
                  <td className="px-5 py-2.5 font-mono text-xs text-slate-800">
                    {plugin.id}:{plugin.version}
                  </td>
                  <td className="px-5 py-2.5 text-right text-xs text-slate-500">
                    {plugin.scope}
                  </td>
                </tr>
              ))}
              {gradle.dependencies.map((dep) => (
                <tr
                  key={`${dep.configuration}-${dep.coordinate}`}
                  className="hover:bg-slate-50/70"
                >
                  <td className="px-5 py-2.5 font-mono text-xs text-slate-600">
                    {dep.configuration}
                  </td>
                  <td className="px-5 py-2.5 font-mono text-xs text-slate-800">
                    {dep.isPlatform ? `platform("${dep.coordinate}")` : dep.coordinate}
                  </td>
                  <td className="px-5 py-2.5 text-right text-xs text-slate-500">
                    :app
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>
    </div>
  );
}
