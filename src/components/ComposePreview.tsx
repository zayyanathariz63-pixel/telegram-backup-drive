import { useState } from 'react';
import { RotateCcw } from 'lucide-react';

interface ComposePreviewProps {
  onOpenMainActivity: () => void;
}

export function ComposePreview({ onOpenMainActivity }: ComposePreviewProps) {
  const [mediaPermissionGranted, setMediaPermissionGranted] = useState(false);

  return (
    <div className="mx-auto flex w-full max-w-4xl flex-col items-start gap-8 px-5 py-8 sm:px-8 lg:flex-row lg:items-center lg:justify-between">
      <div className="max-w-md space-y-4">
        <h1 className="text-2xl font-bold tracking-tight text-slate-900">
          Pratinjau Layar BackupHome
        </h1>
        <p className="text-sm leading-relaxed text-slate-600">
          Simulasi visual layar Jetpack Compose dari file{' '}
          <button
            type="button"
            onClick={onOpenMainActivity}
            className="font-mono text-[13px] font-medium text-teal-700 underline decoration-teal-700/30 underline-offset-2 hover:decoration-teal-700"
          >
            MainActivity.kt
          </button>
          . Klik tombol di dalam layar ponsel untuk mencoba perubahan state{' '}
          <span className="font-mono text-xs text-slate-800">
            mediaPermissionGranted
          </span>
          .
        </p>

        <div className="space-y-2 border-t border-slate-200 pt-4 text-[13px] text-slate-600">
          <p>
            Status izin saat ini:{' '}
            <span className="font-medium text-slate-900">
              {mediaPermissionGranted ? 'diberikan' : 'belum diberikan'}
            </span>
          </p>
          <p className="text-xs text-slate-500">
            Pratinjau ini hanya memodelkan layar awal Compose dan belum melakukan pemindaian MediaStore atau upload Telegram asli.
          </p>
        </div>

        <button
          type="button"
          onClick={() => setMediaPermissionGranted(false)}
          disabled={!mediaPermissionGranted}
          className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 transition-colors hover:bg-slate-50 disabled:cursor-not-allowed disabled:opacity-50"
        >
          <RotateCcw className="h-3.5 w-3.5" aria-hidden="true" />
          <span>Reset izin</span>
        </button>
      </div>

      <div className="w-full max-w-[340px] shrink-0 self-center rounded-[28px] border border-slate-300 bg-slate-900 p-2.5 shadow-sm lg:self-auto">
        <div className="overflow-hidden rounded-[20px] bg-white">
          <div className="flex items-center justify-between px-5 pb-2 pt-3 text-[11px] font-medium text-slate-500 tabular-nums">
            <span>09:41</span>
            <span>Android 15</span>
          </div>

          <div className="flex min-h-[520px] flex-col gap-3.5 px-6 pb-8 pt-6 text-[15px] leading-snug text-[#1C1B1F]">
            <h2 className="text-[26px] font-normal leading-8 tracking-tight text-[#1C1B1F]">
              Telegram Auto Backup
            </h2>
            <p>Tujuan: Telegram Saved Messages</p>
            <p>Cakupan: semua foto dan video yang dapat dibaca dari Gallery</p>
            <p className="font-medium">
              {mediaPermissionGranted
                ? 'Izin media: diberikan'
                : 'Izin media: belum diberikan'}
            </p>
            {!mediaPermissionGranted && (
              <div className="py-1">
                <button
                  type="button"
                  onClick={() => setMediaPermissionGranted(true)}
                  className="rounded-full bg-[#6750A4] px-6 py-2.5 text-sm font-medium text-white transition-colors hover:bg-[#5b4594] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#6750A4]"
                >
                  Izinkan akses Gallery
                </button>
              </div>
            )}
            <p>Status: fondasi aplikasi. Upload Telegram belum aktif.</p>
            <p>
              Langkah berikutnya: integrasi TDLib, antrean upload, dan pengaturan
              backup.
            </p>
          </div>
        </div>
      </div>
    </div>
  );
}
