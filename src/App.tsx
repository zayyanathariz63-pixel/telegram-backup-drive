import { useMemo, useState } from 'react';
import { Download, FolderTree, X } from 'lucide-react';
import {
  PROJECT_FILES,
  PROJECT_ROOT_NAME,
  type ProjectFile,
} from './data/projectFiles';
import {
  buildFileTree,
  collectFolderPaths,
  createZipArchive,
  filterProjectFiles,
} from './utils/projectUtils';
import { FileTreeSidebar } from './components/FileTreeSidebar';
import { CodeViewer } from './components/CodeViewer';
import { StructureOverview } from './components/StructureOverview';
import { ComposePreview } from './components/ComposePreview';

type ActiveTab = 'explorer' | 'structure' | 'preview';

export default function App() {
  const fullTree = useMemo(() => buildFileTree(PROJECT_FILES), []);
  const allFolderPaths = useMemo(
    () => collectFolderPaths(fullTree),
    [fullTree]
  );

  const [activeTab, setActiveTab] = useState<ActiveTab>('explorer');
  const [selectedPath, setSelectedPath] = useState<string>(
    'app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt'
  );
  const [expandedFolders, setExpandedFolders] = useState<Set<string>>(
    () => new Set(allFolderPaths)
  );
  const [searchQuery, setSearchQuery] = useState('');
  const [mobileDrawerOpen, setMobileDrawerOpen] = useState(false);

  const filteredFiles = useMemo(
    () => filterProjectFiles(PROJECT_FILES, searchQuery),
    [searchQuery]
  );
  const visibleTree = useMemo(
    () => buildFileTree(filteredFiles),
    [filteredFiles]
  );
  const selectedFile = useMemo(
    () =>
      PROJECT_FILES.find((f) => f.path === selectedPath) ?? PROJECT_FILES[0],
    [selectedPath]
  );

  const handleToggleFolder = (folderPath: string) => {
    setExpandedFolders((prev) => {
      const next = new Set(prev);
      if (next.has(folderPath)) {
        next.delete(folderPath);
      } else {
        next.add(folderPath);
      }
      return next;
    });
  };

  const handleExpandAll = () => setExpandedFolders(new Set(allFolderPaths));
  const handleCollapseAll = () => setExpandedFolders(new Set());

  const handleSelectFile = (path: string) => {
    setSelectedPath(path);
    setActiveTab('explorer');
    setMobileDrawerOpen(false);
  };

  const triggerBlobDownload = (blob: Blob, filename: string) => {
    const url = URL.createObjectURL(blob);
    const link = document.createElement('a');
    link.href = url;
    link.download = filename;
    document.body.appendChild(link);
    link.click();
    document.body.removeChild(link);
    window.setTimeout(() => URL.revokeObjectURL(url), 1000);
  };

  const handleDownloadFile = (file: ProjectFile) => {
    const blob = new Blob([file.content], { type: 'text/plain;charset=utf-8' });
    triggerBlobDownload(blob, file.name);
  };

  const handleDownloadZip = () => {
    const zipBytes = createZipArchive(
      PROJECT_FILES.map((f) => ({ path: f.path, content: f.content })),
      PROJECT_ROOT_NAME
    );
    const arrayBuffer = zipBytes.buffer.slice(
      zipBytes.byteOffset,
      zipBytes.byteOffset + zipBytes.byteLength
    ) as ArrayBuffer;
    const blob = new Blob([arrayBuffer], { type: 'application/zip' });
    triggerBlobDownload(blob, `${PROJECT_ROOT_NAME}.zip`);
  };

  return (
    <div className="flex min-h-screen flex-col bg-slate-50 text-slate-900">
      <header className="sticky top-0 z-30 flex h-14 items-center justify-between gap-8 border-b border-slate-200 bg-white px-4 sm:px-6">
        <a
          href="#explorer"
          onClick={(e) => {
            e.preventDefault();
            setActiveTab('explorer');
          }}
          className="font-mono text-sm font-semibold tracking-tight text-slate-900 whitespace-nowrap shrink-0 focus-visible:outline-2 focus-visible:outline-teal-600"
        >
          {PROJECT_ROOT_NAME}
        </a>

        <nav
          aria-label="Navigasi utama"
          className="hidden sm:flex items-center gap-6 text-[13px] font-medium"
        >
          {(
            [
              ['explorer', 'Explorer'],
              ['structure', 'Struktur'],
              ['preview', 'Pratinjau'],
            ] as const
          ).map(([id, label]) => {
            const isActive = activeTab === id;
            return (
              <button
                key={id}
                type="button"
                onClick={() => setActiveTab(id)}
                aria-current={isActive ? 'page' : undefined}
                className={`relative py-4 transition-colors whitespace-nowrap shrink-0 ${
                  isActive
                    ? 'text-teal-700'
                    : 'text-slate-600 hover:text-slate-900'
                }`}
              >
                {label}
                {isActive && (
                  <span
                    aria-hidden="true"
                    className="absolute inset-x-0 bottom-0 h-0.5 bg-teal-600"
                  />
                )}
              </button>
            );
          })}
        </nav>

        <button
          type="button"
          onClick={handleDownloadZip}
          className="inline-flex items-center gap-1.5 rounded-md bg-teal-700 px-3.5 py-2 text-xs font-semibold text-white transition-colors hover:bg-teal-800 whitespace-nowrap shrink-0 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-teal-700"
        >
          <Download className="h-3.5 w-3.5" aria-hidden="true" />
          <span>Unduh ZIP</span>
        </button>
      </header>

      <div className="flex border-b border-slate-200 bg-white px-4 sm:hidden">
        {(
          [
            ['explorer', 'Explorer'],
            ['structure', 'Struktur'],
            ['preview', 'Pratinjau'],
          ] as const
        ).map(([id, label]) => {
          const isActive = activeTab === id;
          return (
            <button
              key={id}
              type="button"
              onClick={() => setActiveTab(id)}
              aria-current={isActive ? 'page' : undefined}
              className={`flex-1 border-b-2 py-2.5 text-center text-xs font-medium transition-colors whitespace-nowrap ${
                isActive
                  ? 'border-teal-600 text-teal-700'
                  : 'border-transparent text-slate-600'
              }`}
            >
              {label}
            </button>
          );
        })}
      </div>

      <main className="flex min-h-0 flex-1">
        {activeTab === 'explorer' && (
          <div className="flex min-h-[calc(100vh-3.5rem)] w-full min-w-0 flex-col lg:flex-row">
            <aside className="hidden w-[304px] shrink-0 border-r border-slate-200 bg-white lg:block">
              <FileTreeSidebar
                tree={visibleTree}
                selectedPath={selectedFile.path}
                expandedFolders={expandedFolders}
                searchQuery={searchQuery}
                totalFiles={PROJECT_FILES.length}
                matchedFiles={filteredFiles.length}
                onSelectFile={handleSelectFile}
                onToggleFolder={handleToggleFolder}
                onSearchChange={setSearchQuery}
                onExpandAll={handleExpandAll}
                onCollapseAll={handleCollapseAll}
              />
            </aside>

            <div className="flex items-center justify-between border-b border-slate-200 bg-slate-50 px-4 py-2 lg:hidden">
              <button
                type="button"
                onClick={() => setMobileDrawerOpen(true)}
                className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 whitespace-nowrap"
              >
                <FolderTree className="h-3.5 w-3.5 text-slate-500" aria-hidden="true" />
                <span>Daftar File</span>
              </button>
              <span className="truncate pl-3 font-mono text-xs text-slate-500">
                {selectedFile.name}
              </span>
            </div>

            {mobileDrawerOpen && (
              <div
                className="fixed inset-0 z-50 flex lg:hidden"
                role="dialog"
                aria-modal="true"
                aria-label="Daftar file proyek"
              >
                <button
                  type="button"
                  aria-label="Tutup daftar file"
                  onClick={() => setMobileDrawerOpen(false)}
                  className="fixed inset-0 bg-slate-900/40"
                />
                <div className="relative z-10 flex h-full w-[290px] max-w-[85vw] flex-col bg-white shadow-xl">
                  <div className="flex items-center justify-between border-b border-slate-200 px-4 py-3">
                    <span className="text-sm font-semibold text-slate-900">
                      File Proyek
                    </span>
                    <button
                      type="button"
                      onClick={() => setMobileDrawerOpen(false)}
                      aria-label="Tutup panel"
                      className="rounded-md p-1 text-slate-500 hover:bg-slate-100 hover:text-slate-900"
                    >
                      <X className="h-4 w-4" aria-hidden="true" />
                    </button>
                  </div>
                  <div className="min-h-0 flex-1">
                    <FileTreeSidebar
                      tree={visibleTree}
                      selectedPath={selectedFile.path}
                      expandedFolders={expandedFolders}
                      searchQuery={searchQuery}
                      totalFiles={PROJECT_FILES.length}
                      matchedFiles={filteredFiles.length}
                      onSelectFile={handleSelectFile}
                      onToggleFolder={handleToggleFolder}
                      onSearchChange={setSearchQuery}
                      onExpandAll={handleExpandAll}
                      onCollapseAll={handleCollapseAll}
                    />
                  </div>
                </div>
              </div>
            )}

            <div className="min-w-0 flex-1">
              <CodeViewer
                file={selectedFile}
                onDownloadFile={handleDownloadFile}
              />
            </div>
          </div>
        )}

        {activeTab === 'structure' && (
          <div className="w-full min-w-0 bg-slate-50">
            <StructureOverview
              files={PROJECT_FILES}
              onOpenFile={handleSelectFile}
            />
          </div>
        )}

        {activeTab === 'preview' && (
          <div className="flex w-full min-w-0 items-center bg-slate-50">
            <ComposePreview
              onOpenMainActivity={() =>
                handleSelectFile(
                  'app/src/main/java/id/tmpa/telegramautobackup/MainActivity.kt'
                )
              }
            />
          </div>
        )}
      </main>
    </div>
  );
}
