'use strict';

/**
 * Shared filter for internal temporary files and NAS/OS metadata entries
 * (Synology @eaDir/#recycle/#snapshot, macOS .DS_Store/._*, Windows Thumbs.db/desktop.ini).
 */

const DEFAULT_SYSTEM_IGNORE_EXACT = new Set([
  '@eadir',
  '#recycle',
  '#snapshot',
  '@synoresource',
  '@synoeastream',
  '@tmp',
  '.ds_store',
  'thumbs.db',
  'desktop.ini',
  '$recycle.bin',
  'system volume information'
]);

function parseBoolFlag(val, fallback = false) {
  if (val === undefined || val === null || val === '') return fallback;
  if (typeof val === 'boolean') return val;
  const s = String(val).trim().toLowerCase();
  if (s === '1' || s === 'true' || s === 'yes' || s === 'on') return true;
  if (s === '0' || s === 'false' || s === 'no' || s === 'off') return false;
  return fallback;
}

function parseExtraIgnoreNames(raw) {
  if (!raw) return null;
  const list = Array.isArray(raw) ? raw : String(raw).split(',');
  const set = new Set();
  for (const item of list) {
    const cleaned = String(item || '').trim().toLowerCase();
    if (cleaned) set.add(cleaned);
  }
  return set.size > 0 ? set : null;
}

function createIgnoreMatcher(options = {}) {
  const hasShowOpt = options.showSystemFiles !== undefined && options.showSystemFiles !== null;
  const hasNamesOpt = options.ignoreNames !== undefined && options.ignoreNames !== null;
  const fixedShow = hasShowOpt ? parseBoolFlag(options.showSystemFiles, false) : null;
  const fixedExtra = hasNamesOpt ? parseExtraIgnoreNames(options.ignoreNames) : null;

  return function isIgnoredEntry(name) {
    const raw = String(name || '');
    if (!raw) return false;
    // Always hide p2pbeam's own atomic upload/staging temp files.
    if (raw.startsWith('.tmp-') || raw.startsWith('.part-')) return true;

    const lower = raw.toLowerCase();
    const extra = hasNamesOpt ? fixedExtra : parseExtraIgnoreNames(process.env.P2PBEAM_IGNORE_NAMES);
    if (extra && extra.has(lower)) return true;

    const showSystem = hasShowOpt ? fixedShow : parseBoolFlag(process.env.P2PBEAM_SHOW_SYSTEM_FILES, false);
    if (showSystem) return false;

    if (DEFAULT_SYSTEM_IGNORE_EXACT.has(lower)) return true;
    if (raw.startsWith('._')) return true;
    return false;
  };
}

function isIgnoredEntry(name, options) {
  return createIgnoreMatcher(options)(name);
}

module.exports = {
  DEFAULT_SYSTEM_IGNORE_EXACT,
  createIgnoreMatcher,
  isIgnoredEntry
};
