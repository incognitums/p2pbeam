'use strict';

/**
 * Trusted devices file manager wrapping p2pgate's device-registry rules.
 * Supports listing, approving (trusted/scram), revoking, and inspecting devices.
 */

const fs = require('node:fs');
const path = require('node:path');
const bridge = require('./p2pgate-bridge');

const HEX_64_RE = /^[0-9a-f]{64}$/i;
function isHex64(value) {
  return typeof value === 'string' && HEX_64_RE.test(value);
}

function readTrustedDevices(filePath) {
  if (!filePath || !fs.existsSync(filePath)) return [];
  const raw = fs.readFileSync(filePath, 'utf8');
  const lines = raw.split(/\r?\n/);
  const entries = [];

  for (let i = 0; i < lines.length; i++) {
    const parsed = bridge.deviceRegistry.parseDeviceLine(lines[i]);
    if (parsed.error) {
      entries.push({ line: i + 1, raw: lines[i], error: parsed.error });
      continue;
    }
    if (!parsed.entry) continue;
    const e = parsed.entry;
    const expired = e.expiresAt !== null && Date.now() > e.expiresAt;
    entries.push({
      line: i + 1,
      key: e.key,
      profile: e.profile,
      label: e.label,
      expires: e.expiresText || null,
      active: !expired
    });
  }

  return entries;
}

function writeTrustedDevicesRaw(filePath, lines) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true, mode: 0o700 });
  const tmp = `${filePath}.tmp-${process.pid}`;
  const content = lines.length ? lines.join('\n') + '\n' : '';
  fs.writeFileSync(tmp, content, { mode: 0o600 });
  fs.renameSync(tmp, filePath);
}

function approveDevice(filePath, { key, mode = 'trusted', expires = null, permanent = false, label = '' }) {
  const { validateDeviceAddOptions, formatDeviceLine, parseDeviceLine } = bridge.deviceRegistry;

  const cleanKey = String(key || '').trim().toLowerCase();
  if (!isHex64(cleanKey)) {
    throw new Error('public key must be 64 hex characters');
  }

  const check = validateDeviceAddOptions({
    profile: mode,
    expires: expires || null,
    permanent: mode === 'trusted' && !expires ? true : Boolean(permanent)
  });
  if (!check.ok) {
    throw new Error(check.error);
  }

  const formatted = formatDeviceLine({
    key: cleanKey,
    profile: mode,
    expires: expires || undefined,
    label: label || undefined
  });

  const existingLines = fs.existsSync(filePath)
    ? fs.readFileSync(filePath, 'utf8').split(/\r?\n/).filter((l) => l.trim() !== '')
    : [];

  const filtered = existingLines.filter((line) => {
    const parsed = parseDeviceLine(line);
    return !parsed.entry || parsed.entry.key !== cleanKey;
  });
  filtered.push(formatted);
  writeTrustedDevicesRaw(filePath, filtered);

  return readTrustedDevices(filePath);
}

function revokeDevice(filePath, key) {
  const { parseDeviceLine } = bridge.deviceRegistry;
  const cleanKey = String(key || '').trim().toLowerCase();
  if (!isHex64(cleanKey)) {
    throw new Error('public key must be 64 hex characters');
  }

  if (!fs.existsSync(filePath)) return [];
  const existingLines = fs.readFileSync(filePath, 'utf8').split(/\r?\n/).filter((l) => l.trim() !== '');
  const filtered = existingLines.filter((line) => {
    const parsed = parseDeviceLine(line);
    return !parsed.entry || parsed.entry.key !== cleanKey;
  });
  writeTrustedDevicesRaw(filePath, filtered);
  return readTrustedDevices(filePath);
}

module.exports = {
  readTrustedDevices,
  approveDevice,
  revokeDevice
};
