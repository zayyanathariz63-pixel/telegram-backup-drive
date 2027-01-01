import type { ProjectFileLanguage } from '../data/projectFiles';

export type TokenType =
  | 'plain'
  | 'keyword'
  | 'string'
  | 'comment'
  | 'number'
  | 'annotation'
  | 'tag'
  | 'attr'
  | 'heading'
  | 'key';

export interface CodeToken {
  type: TokenType;
  value: string;
}

const KOTLIN_KEYWORDS = new Set([
  'package',
  'import',
  'class',
  'data',
  'private',
  'public',
  'internal',
  'protected',
  'val',
  'var',
  'fun',
  'override',
  'if',
  'else',
  'return',
  'while',
  'null',
  'true',
  'false',
  'arrayOf',
  'mutableListOf',
]);

const GRADLE_KEYWORDS = new Set([
  'plugins',
  'android',
  'defaultConfig',
  'buildFeatures',
  'dependencies',
  'pluginManagement',
  'dependencyResolutionManagement',
  'repositories',
  'id',
  'version',
  'apply',
  'include',
  'implementation',
  'debugImplementation',
  'platform',
  'val',
  'var',
  'true',
  'false',
]);

function tokenizeKotlinOrGradle(
  line: string,
  inBlockComment: boolean,
  isGradle: boolean
): {
  tokens: CodeToken[];
  inBlockComment: boolean;
} {
  const keywordSet = isGradle ? GRADLE_KEYWORDS : KOTLIN_KEYWORDS;
  const tokens: CodeToken[] = [];
  let i = 0;
  let block = inBlockComment;

  while (i < line.length) {
    if (block) {
      const endIdx = line.indexOf('*/', i);
      if (endIdx === -1) {
        tokens.push({ type: 'comment', value: line.slice(i) });
        return { tokens, inBlockComment: true };
      }
      tokens.push({ type: 'comment', value: line.slice(i, endIdx + 2) });
      i = endIdx + 2;
      block = false;
      continue;
    }

    if (line.startsWith('/*', i)) {
      const endIdx = line.indexOf('*/', i + 2);
      if (endIdx === -1) {
        tokens.push({ type: 'comment', value: line.slice(i) });
        return { tokens, inBlockComment: true };
      }
      tokens.push({ type: 'comment', value: line.slice(i, endIdx + 2) });
      i = endIdx + 2;
      continue;
    }

    if (line.startsWith('//', i)) {
      tokens.push({ type: 'comment', value: line.slice(i) });
      break;
    }

    if (line[i] === '"') {
      let j = i + 1;
      while (j < line.length) {
        if (line[j] === '\\') {
          j += 2;
          continue;
        }
        if (line[j] === '"') {
          j += 1;
          break;
        }
        j += 1;
      }
      tokens.push({ type: 'string', value: line.slice(i, j) });
      i = j;
      continue;
    }

    if (line[i] === '@' && /[A-Za-z]/.test(line[i + 1] ?? '')) {
      let j = i + 1;
      while (j < line.length && /[A-Za-z0-9_]/.test(line[j])) j++;
      tokens.push({ type: 'annotation', value: line.slice(i, j) });
      i = j;
      continue;
    }

    if (/[A-Za-z_]/.test(line[i])) {
      let j = i + 1;
      while (j < line.length && /[A-Za-z0-9_]/.test(line[j])) j++;
      const word = line.slice(i, j);
      tokens.push({
        type: keywordSet.has(word) ? 'keyword' : 'plain',
        value: word,
      });
      i = j;
      continue;
    }

    if (/[0-9]/.test(line[i])) {
      let j = i + 1;
      while (j < line.length && /[0-9.]/.test(line[j])) j++;
      tokens.push({ type: 'number', value: line.slice(i, j) });
      i = j;
      continue;
    }

    let j = i + 1;
    while (
      j < line.length &&
      !/[A-Za-z0-9_"/@]/.test(line[j]) &&
      !line.startsWith('/*', j) &&
      !line.startsWith('//', j)
    ) {
      j++;
    }
    tokens.push({ type: 'plain', value: line.slice(i, j) });
    i = j;
  }

  return { tokens, inBlockComment: block };
}

function tokenizeXml(line: string): CodeToken[] {
  const tokens: CodeToken[] = [];
  let i = 0;

  while (i < line.length) {
    if (line[i] === '<') {
      const tagEnd = line.indexOf('>', i);
      const end = tagEnd === -1 ? line.length : tagEnd + 1;
      const chunk = line.slice(i, end);

      let c = 0;
      const matchTag = chunk.match(/^<\/?[A-Za-z0-9_:-]+/);
      if (matchTag) {
        tokens.push({ type: 'tag', value: matchTag[0] });
        c = matchTag[0].length;
      }

      while (c < chunk.length) {
        const rest = chunk.slice(c);
        const attrMatch = rest.match(/^\s+([A-Za-z0-9_:-]+)=/);
        if (attrMatch) {
          const leadingWs = attrMatch[0].slice(0, attrMatch[0].indexOf(attrMatch[1]));
          if (leadingWs) tokens.push({ type: 'plain', value: leadingWs });
          tokens.push({ type: 'attr', value: attrMatch[1] });
          tokens.push({ type: 'plain', value: '=' });
          c += attrMatch[0].length;
          continue;
        }
        if (chunk[c] === '"') {
          const closeQuote = chunk.indexOf('"', c + 1);
          const qEnd = closeQuote === -1 ? chunk.length : closeQuote + 1;
          tokens.push({ type: 'string', value: chunk.slice(c, qEnd) });
          c = qEnd;
          continue;
        }
        if (rest === '/>' || rest === '>') {
          tokens.push({ type: 'tag', value: rest });
          c += rest.length;
          continue;
        }
        tokens.push({ type: 'plain', value: chunk[c] });
        c += 1;
      }

      i = end;
      continue;
    }

    const nextTag = line.indexOf('<', i);
    const end = nextTag === -1 ? line.length : nextTag;
    tokens.push({ type: 'plain', value: line.slice(i, end) });
    i = end;
  }

  return tokens;
}

function tokenizeProperties(line: string): CodeToken[] {
  const trimmed = line.trim();
  if (trimmed.startsWith('#') || trimmed.startsWith('!')) {
    return [{ type: 'comment', value: line }];
  }
  const eqIndex = line.indexOf('=');
  if (eqIndex === -1) {
    return [{ type: 'plain', value: line }];
  }
  return [
    { type: 'key', value: line.slice(0, eqIndex) },
    { type: 'plain', value: '=' },
    { type: 'string', value: line.slice(eqIndex + 1) },
  ];
}

function tokenizeMarkdown(line: string): CodeToken[] {
  if (/^#{1,6}\s/.test(line)) {
    return [{ type: 'heading', value: line }];
  }
  if (/^(\s*[-*]|\s*\d+\.)\s/.test(line)) {
    const markerMatch = line.match(/^(\s*(?:[-*]|\d+\.))\s(.*)$/);
    if (markerMatch) {
      return [
        { type: 'keyword', value: markerMatch[1] },
        { type: 'plain', value: ` ${markerMatch[2]}` },
      ];
    }
  }
  return [{ type: 'plain', value: line }];
}

export function highlightLines(
  content: string,
  language: ProjectFileLanguage
): CodeToken[][] {
  const lines = content.endsWith('\n')
    ? content.slice(0, -1).split('\n')
    : content.split('\n');

  let inBlockComment = false;
  return lines.map((line) => {
    if (language === 'kotlin' || language === 'gradle') {
      const result = tokenizeKotlinOrGradle(
        line,
        inBlockComment,
        language === 'gradle'
      );
      inBlockComment = result.inBlockComment;
      return result.tokens;
    }
    if (language === 'xml') {
      return tokenizeXml(line);
    }
    if (language === 'properties') {
      return tokenizeProperties(line);
    }
    if (language === 'shell') {
      if (line.trimStart().startsWith('#')) {
        return [{ type: 'comment', value: line }];
      }
      return [{ type: 'plain', value: line }];
    }
    if (language === 'text') {
      return [{ type: 'plain', value: line }];
    }
    return tokenizeMarkdown(line);
  });
}

export const TOKEN_CLASS_MAP: Record<TokenType, string> = {
  plain: 'text-slate-800',
  keyword: 'text-teal-700 font-medium',
  string: 'text-emerald-700',
  comment: 'text-slate-400 italic',
  number: 'text-amber-700',
  annotation: 'text-sky-700',
  tag: 'text-teal-700 font-medium',
  attr: 'text-sky-700',
  heading: 'text-slate-900 font-semibold',
  key: 'text-teal-700 font-medium',
};
