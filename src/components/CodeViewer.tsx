import { useEffect, useMemo, useState } from 'react';
import { Check, ChevronRight, Copy, Download } from 'lucide-react';
import { PROJECT_ROOT_NAME, type ProjectFile } from '../data/projectFiles';
import { countLines, formatBytes, getByteLength } from '../utils/projectUtils';
import { highlightLines, TOKEN_CLASS_MAP } from '../utils/syntaxHighlight';

interface CodeViewerProps {
  file: ProjectFile;
  onDownloadFile: (file: ProjectFile) => void;
}

function renderInlineMarkdown(text: string) {
  const parts = text.split(/(\*\*[^*]+\*\*)/g);
  return parts.map((part, idx) => {
    if (part.startsWith('**') && part.endsWith('**')) {
      return (
        <strong key={idx} className="font-semibold text-slate-900">
          {part.slice(2, -2)}
        </strong>
      );
    }
    return <span key={idx}>{part}</span>;
  });
}

function MarkdownPreview({ content }: { content: string }) {
  const blocks = useMemo(() => {
    const lines = content.split('\n');
    const elements: Array<
      | { type: 'h1'; text: string }
      | { type: 'h2'; text: string }
      | { type: 'p'; text: string }
      | { type: 'ul'; items: string[] }
      | { type: 'ol'; items: string[] }
    > = [];

    let i = 0;
    while (i < lines.length) {
      const line = lines[i].trim();
      if (!line) {
        i++;
        continue;
      }
      if (line.startsWith('# ')) {
        elements.push({ type: 'h1', text: line.slice(2) });
        i++;
        continue;
      }
      if (line.startsWith('## ')) {
        elements.push({ type: 'h2', text: line.slice(3) });
        i++;
        continue;
      }
      if (line.startsWith('- ')) {
        const items: string[] = [];
        while (i < lines.length && lines[i].trim().startsWith('- ')) {
          items.push(lines[i].trim().slice(2));
          i++;
        }
        elements.push({ type: 'ul', items });
        continue;
      }
      if (/^\d+\.\s/.test(line)) {
        const items: string[] = [];
        while (i < lines.length && /^\d+\.\s/.test(lines[i].trim())) {
          items.push(lines[i].trim().replace(/^\d+\.\s/, ''));
          i++;
        }
        elements.push({ type: 'ol', items });
        continue;
      }
      const paraLines: string[] = [line];
      i++;
      while (
        i < lines.length &&
        lines[i].trim() &&
        !lines[i].trim().startsWith('#') &&
        !lines[i].trim().startsWith('- ') &&
        !/^\d+\.\s/.test(lines[i].trim())
      ) {
        paraLines.push(lines[i].trim());
        i++;
      }
      elements.push({ type: 'p', text: paraLines.join(' ') });
    }
    return elements;
  }, [content]);

  return (
    <article className="max-w-3xl px-6 py-7 text-[15px] leading-relaxed text-slate-700">
      {blocks.map((block, idx) => {
        if (block.type === 'h1') {
          return (
            <h1
              key={idx}
              className="mb-4 text-2xl font-bold tracking-tight text-slate-900"
            >
              {block.text}
            </h1>
          );
        }
        if (block.type === 'h2') {
          return (
            <h2
              key={idx}
              className="mb-3 mt-7 border-b border-slate-200 pb-2 text-lg font-semibold tracking-tight text-slate-900"
            >
              {block.text}
            </h2>
          );
        }
        if (block.type === 'ul') {
          return (
            <ul key={idx} className="mb-4 list-disc space-y-1.5 pl-5">
              {block.items.map((item, i) => (
                <li key={i}>{renderInlineMarkdown(item)}</li>
              ))}
            </ul>
          );
        }
        if (block.type === 'ol') {
          return (
            <ol key={idx} className="mb-4 list-decimal space-y-1.5 pl-5">
              {block.items.map((item, i) => (
                <li key={i}>{renderInlineMarkdown(item)}</li>
              ))}
            </ol>
          );
        }
        return (
          <p key={idx} className="mb-4">
            {renderInlineMarkdown(block.text)}
          </p>
        );
      })}
    </article>
  );
}

export function CodeViewer({ file, onDownloadFile }: CodeViewerProps) {
  const [copied, setCopied] = useState(false);
  const [markdownMode, setMarkdownMode] = useState<'source' | 'rendered'>('source');

  useEffect(() => {
    setCopied(false);
  }, [file.path]);

  const pathSegments = useMemo(() => file.path.split('/'), [file.path]);
  const lineCount = useMemo(() => countLines(file.content), [file.content]);
  const byteSize = useMemo(() => formatBytes(getByteLength(file.content)), [file.content]);
  const tokenizedLines = useMemo(
    () => highlightLines(file.content, file.language),
    [file.content, file.language]
  );

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(file.content);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 2000);
    } catch {
      const textarea = document.createElement('textarea');
      textarea.value = file.content;
      textarea.style.position = 'fixed';
      textarea.style.opacity = '0';
      document.body.appendChild(textarea);
      textarea.select();
      document.execCommand('copy');
      document.body.removeChild(textarea);
      setCopied(true);
      window.setTimeout(() => setCopied(false), 2000);
    }
  };

  return (
    <section className="flex h-full min-w-0 flex-col bg-white">
      <div className="border-b border-slate-200 px-5 py-3.5 sm:px-6">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div className="min-w-0">
            <nav
              aria-label="Jalur file"
              className="flex flex-wrap items-center gap-1 font-mono text-[13px] text-slate-500"
            >
              <span className="truncate">{PROJECT_ROOT_NAME}</span>
              {pathSegments.map((segment, index) => {
                const isLast = index === pathSegments.length - 1;
                return (
                  <span key={`${segment}-${index}`} className="flex items-center gap-1">
                    <ChevronRight
                      className="h-3.5 w-3.5 shrink-0 text-slate-300"
                      aria-hidden="true"
                    />
                    <span
                      className={
                        isLast ? 'font-medium text-slate-900' : 'text-slate-500'
                      }
                    >
                      {segment}
                    </span>
                  </span>
                );
              })}
            </nav>

            <div className="mt-1.5 flex flex-wrap items-center gap-2 text-xs text-slate-500">
              <span>{file.languageLabel}</span>
              <span aria-hidden="true">·</span>
              <span className="tabular-nums">{lineCount} baris</span>
              <span aria-hidden="true">·</span>
              <span className="tabular-nums">{byteSize}</span>
              <span aria-hidden="true" className="hidden sm:inline">
                ·
              </span>
              <span className="hidden sm:inline text-slate-500">
                {file.description}
              </span>
            </div>
          </div>

          <div className="flex items-center gap-2 shrink-0">
            {file.language === 'markdown' && (
              <div
                className="flex items-center rounded-md bg-slate-100 p-0.5"
                role="tablist"
                aria-label="Mode tampilan README"
              >
                <button
                  type="button"
                  role="tab"
                  aria-selected={markdownMode === 'source'}
                  onClick={() => setMarkdownMode('source')}
                  className={`rounded px-2.5 py-1 text-xs font-medium transition-colors whitespace-nowrap shrink-0 ${
                    markdownMode === 'source'
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  Sumber
                </button>
                <button
                  type="button"
                  role="tab"
                  aria-selected={markdownMode === 'rendered'}
                  onClick={() => setMarkdownMode('rendered')}
                  className={`rounded px-2.5 py-1 text-xs font-medium transition-colors whitespace-nowrap shrink-0 ${
                    markdownMode === 'rendered'
                      ? 'bg-white text-slate-900 shadow-xs'
                      : 'text-slate-600 hover:text-slate-900'
                  }`}
                >
                  Pratinjau
                </button>
              </div>
            )}

            <button
              type="button"
              onClick={handleCopy}
              className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 transition-colors hover:bg-slate-50 hover:text-slate-900 whitespace-nowrap shrink-0 focus-visible:outline-2 focus-visible:outline-teal-600"
            >
              {copied ? (
                <>
                  <Check className="h-3.5 w-3.5 text-teal-600" aria-hidden="true" />
                  <span>Disalin</span>
                </>
              ) : (
                <>
                  <Copy className="h-3.5 w-3.5 text-slate-500" aria-hidden="true" />
                  <span>Salin</span>
                </>
              )}
            </button>

            <button
              type="button"
              onClick={() => onDownloadFile(file)}
              className="inline-flex items-center gap-1.5 rounded-md border border-slate-200 bg-white px-3 py-1.5 text-xs font-medium text-slate-700 transition-colors hover:bg-slate-50 hover:text-slate-900 whitespace-nowrap shrink-0 focus-visible:outline-2 focus-visible:outline-teal-600"
            >
              <Download className="h-3.5 w-3.5 text-slate-500" aria-hidden="true" />
              <span>Unduh</span>
            </button>
          </div>
        </div>
      </div>

      <div className="min-h-0 flex-1 overflow-auto bg-white">
        {file.language === 'markdown' && markdownMode === 'rendered' ? (
          <MarkdownPreview content={file.content} />
        ) : (
          <pre className="m-0 min-w-max py-4 font-mono text-[13px] leading-6 text-slate-800">
            <code>
              {tokenizedLines.map((tokens, lineIndex) => (
                <div
                  key={lineIndex}
                  className="flex px-4 transition-colors hover:bg-slate-50/90 sm:px-6"
                >
                  <span
                    aria-hidden="true"
                    className="mr-6 inline-block w-7 shrink-0 select-none text-right tabular-nums text-slate-400"
                  >
                    {lineIndex + 1}
                  </span>
                  <span className="whitespace-pre">
                    {tokens.length === 0 ? (
                      ' '
                    ) : (
                      tokens.map((token, tokenIdx) => (
                        <span
                          key={tokenIdx}
                          className={TOKEN_CLASS_MAP[token.type]}
                        >
                          {token.value}
                        </span>
                      ))
                    )}
                  </span>
                </div>
              ))}
            </code>
          </pre>
        )}
      </div>
    </section>
  );
}
