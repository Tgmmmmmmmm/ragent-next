import { readFileSync } from 'node:fs';

const allowedLicenses = new Set([
  '0BSD',
  'Apache-2.0',
  'BSD-2-Clause',
  'BSD-3-Clause',
  'BlueOak-1.0.0',
  'EPL-2.0',
  'ISC',
  'MIT',
  'MIT-0',
  'MPL-2.0',
  'Unicode-3.0',
]);

const licenseAliases = new Map([
  ['Apache 2.0', 'Apache-2.0'],
  ['Apache License 2.0', 'Apache-2.0'],
  ['Apache License, Version 2.0', 'Apache-2.0'],
  ['The Apache License, Version 2.0', 'Apache-2.0'],
  ['The Apache Software License, Version 2.0', 'Apache-2.0'],
  ['Eclipse Distribution License - v 1.0', 'BSD-3-Clause'],
  ['EDL 1.0', 'BSD-3-Clause'],
  ['Eclipse Public License 1.0', 'EPL-1.0'],
  ['Eclipse Public License v2.0', 'EPL-2.0'],
  ['EPL 2.0', 'EPL-2.0'],
  ['MIT License', 'MIT'],
  ['The MIT License', 'MIT'],
]);

const normalizeLicense = (license) => licenseAliases.get(license.trim()) ?? license.trim();

// JUnit 4 is reachable only through Testcontainers' test scope. Keep the
// exception pinned to that artifact instead of allowing EPL-1.0 globally.
const artifactLicenseExceptions = new Map([
  ['junit:junit', new Set(['EPL-1.0'])],
]);

function isAllowedExpression(expression) {
  // Parentheses are not needed by the current manifests. A nested or malformed
  // expression fails closed, rather than silently accepting an unknown license.
  return expression
    .replaceAll('(', ' ')
    .replaceAll(')', ' ')
    .split(/\s+OR\s+/i)
    .some((alternative) => alternative
      .split(/\s+AND\s+/i)
      .every((license) => allowedLicenses.has(normalizeLicense(license))));
}

const failures = [];
const lock = JSON.parse(readFileSync('frontend/package-lock.json', 'utf8'));
let npmCount = 0;

for (const [path, entry] of Object.entries(lock.packages ?? {})) {
  if (!path || !entry.version) continue;
  npmCount += 1;
  if (typeof entry.license !== 'string' || !entry.license.trim()) {
    failures.push(`${path}: missing npm license`);
  } else if (!isAllowedExpression(entry.license)) {
    failures.push(`${path}: disallowed npm license ${entry.license}`);
  }
}

if (npmCount === 0) failures.push('frontend/package-lock.json: no dependency packages found');

const mavenReport = readFileSync('backend/target/licenses/THIRD-PARTY.txt', 'utf8');
const expectedMatch = mavenReport.match(/^Lists of (\d+) third-party dependencies\.$/m);
const mavenLines = mavenReport.split(/\r?\n/).filter((line) => line.startsWith('     ('));
const expectedMavenCount = expectedMatch ? Number(expectedMatch[1]) : -1;

if (expectedMavenCount !== mavenLines.length) {
  failures.push(`Maven report count mismatch: expected ${expectedMavenCount}, found ${mavenLines.length}`);
}

for (const line of mavenLines) {
  const licensePrefix = line.match(/^\s+((?:\([^)]*\)\s*)+)/)?.[1];
  const licenses = licensePrefix
    ? [...licensePrefix.matchAll(/\(([^)]*)\)/g)].map((match) => normalizeLicense(match[1]))
    : [];
  const packageName = line.match(/\(([A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+):[^()\s]+/)?.[1]
    ?? line.trim();

  const artifactException = artifactLicenseExceptions.get(packageName);
  const allowed = licenses.some((license) => allowedLicenses.has(license))
    || (artifactException && licenses.some((license) => artifactException.has(license)));
  if (licenses.length === 0 || !allowed) {
    failures.push(`${packageName}: no allowed Maven license (${licenses.join(', ') || 'missing'})`);
  }
}

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}

console.log(`Dependency license check passed: npm=${npmCount}, maven=${mavenLines.length}`);
