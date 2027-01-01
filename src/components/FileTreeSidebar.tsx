import {
  ChevronDown,
  ChevronRight,
  FileCode2,
  FileText,
  Folder,
  FolderOpen,
  Search,
  Settings2,
  X,
} from 'lucide-react';
import { PROJECT_ROOT_NAME, type ProjectFile } from '../data/projectFiles';
import { type FileTreeNode } from '../utils/projectUtils';

interface FileTreeSidebarProps {
  tree: FileTreeNode[];
  selectedPath: string;
  expandedFolders: Set<string>;
  searchQuery: string;
  totalFiles: number;
  matchedFiles: number;
  onSelectFile: (path: string) => void;
  onToggleFolder: (folderPath: string) => void;
  onSearchChange: (value: string) => void;
  onExpandAll: () => void;
  onCollapseAll: () => void;
}

function getFileIcon(file: ProjectFile) {
  if (file.language === 'kotlin') {
    return <FileCode2 className="h-4 w-4 shrink-0 text-teal-600" aria-hidden="true" />;
  }
  if (file.language === 'gradle' || file.language === 'properties') {
    return <Settings2 className="h-4 w-4 shrink-0 text-slate-500" aria-hidden="true" />;
  }
  return <FileText className="h-4 w-4 shrink-0 text-slate-500" aria-hidden="true" />;
}

export function FileTreeSidebar({
  tree,
  selectedPath,
  expandedFolders,
  searchQuery,
  totalFiles,
  matchedFiles,
  onSelectFile,
  onToggleFolder,
  onSearchChange,
  onExpandAll,
  onCollapseAll,
}: FileTreeSidebarProps) {
  const isSearching = searchQuery.trim().length > 0;

  const renderNodes = (nodes: FileTreeNode[], depth: number) =>
    nodes.map((node) => {
      const paddingLeft = 8 + depth * 10;

      if (node.type === 'folder') {
        const isExpanded = isSearching || expandedFolders.has(node.path);
        return (
          <li key={node.path} role="treeitem" aria-expanded={isExpanded}>
            <button
              type="button"
              onClick={() => onToggleFolder(node.path)}
              style={{ paddingLeft }}
              className="flex w-full items-center gap-1.5 rounded-md py-1.5 pr-2 text-left text-[13px] font-medium text-slate-700 transition-colors hover:bg-slate-100 focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-teal-600"
            >
              {isExpanded ? (
                <ChevronDown className="h-3.5 w-3.5 shrink-0 text-slate-400" aria-hidden="true" />
              ) : (
                <ChevronRight className="h-3.5 w-3.5 shrink-0 text-slate-400" aria-hidden="true" />
              )}
              {isExpanded ? (
                <FolderOpen className="h-4 w-4 shrink-0 text-slate-500" aria-hidden="true" />
              ) : (
                <Folder className="h-4 w-4 shrink-0 text-slate-500" aria-hidden="true" />
              )}
              <span className="truncate">{node.name}</span>
            </button>
            {isExpanded && node.children && node.children.length > 0 && (
              <ul role="group" className="space-y-0.5">
                {renderNodes(node.children, depth + 1)}
              </ul>
            )}
          </li>
        );
      }

      const file = node.file!;
      const isSelected = selectedPath === node.path;

      return (
        <li key={node.path} role="treeitem" aria-selected={isSelected}>
          <button
            type="button"
            onClick={() => onSelectFile(node.path)}
            style={{ paddingLeft: paddingLeft + 12 }}
            aria-current={isSelected ? 'true' : undefined}
            className={`flex w-full items-center gap-2 rounded-md py-1.5 pr-2 text-left text-[13px] transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-teal-600 ${
              isSelected
                ? 'bg-teal-50 font-semibold text-teal-800'
                : 'font-normal text-slate-600 hover:bg-slate-100 hover:text-slate-900'
            }`}
          >
            {getFileIcon(file)}
            <span className="truncate">{node.name}</span>
          </button>
        </li>
      );
    });

  return (
    <div className="flex h-full flex-col">
      <div className="p-3.5 border-b border-slate-200">
        <label htmlFor="file-search-input" className="sr-only">
          Cari file atau isi kode
        </label>
        <div className="relative flex items-center">
          <Search
            className="pointer-events-none absolute left-2.5 h-3.5 w-3.5 text-slate-400"
            aria-hidden="true"
          />
          <input
            id="file-search-input"
            type="search"
            value={searchQuery}
            onChange={(e) => onSearchChange(e.target.value)}
            placeholder="Cari file atau isi kode..."
            className="w-full rounded-md border border-slate-200 bg-slate-50 py-1.5 pl-8 pr-8 text-[13px] text-slate-900 placeholder:text-slate-400 transition-colors focus:border-teal-600 focus:bg-white focus:outline-none"
          />
          {isSearching && (
            <button
              type="button"
              onClick={() => onSearchChange('')}
              aria-label="Hapus pencarian"
              className="absolute right-2 rounded p-0.5 text-slate-400 hover:bg-slate-200/70 hover:text-slate-700"
            >
              <X className="h-3.5 w-3.5" aria-hidden="true" />
            </button>
          )}
        </div>

        <div className="mt-2.5 flex items-center justify-between text-xs text-slate-500">
          <span className="tabular-nums">
            {isSearching
              ? `${matchedFiles} dari ${totalFiles} file`
              : `${totalFiles} file proyek`}
          </span>
          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={onExpandAll}
              className="font-medium text-slate-500 transition-colors hover:text-slate-900 whitespace-nowrap"
            >
              Buka semua
            </button>
            <span aria-hidden="true" className="text-slate-300">
              ·
            </span>
            <button
              type="button"
              onClick={onCollapseAll}
              className="font-medium text-slate-500 transition-colors hover:text-slate-900 whitespace-nowrap"
            >
              Tutup
            </button>
          </div>
        </div>
      </div>

      <div className="flex-1 overflow-y-auto p-2">
        <div className="mb-1 flex items-center gap-1.5 px-2 py-1 text-xs font-semibold text-slate-500">
          <FolderOpen className="h-3.5 w-3.5 shrink-0 text-slate-400" aria-hidden="true" />
          <span className="truncate font-mono">{PROJECT_ROOT_NAME}/</span>
        </div>

        {tree.length === 0 ? (
          <div className="px-3 py-8 text-center">
            <p className="text-[13px] font-medium text-slate-700">
              Tidak ada file yang cocok
            </p>
            <p className="mt-1 text-xs text-slate-500">
              Coba kata kunci lain atau hapus filter pencarian.
            </p>
            <button
              type="button"
              onClick={() => onSearchChange('')}
              className="mt-3 rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 transition-colors hover:bg-slate-50"
            >
              Reset pencarian
            </button>
          </div>
        ) : (
          <ul role="tree" aria-label="Daftar file proyek" className="space-y-0.5">
            {renderNodes(tree, 0)}
          </ul>
        )}
      </div>
    </div>
  );
}
