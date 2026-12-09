import { readFileSync } from 'node:fs';
import {
  parseCycloneDxSbom,
  parseMavenDependencies,
  parseOsvResults,
} from '../../scripts/check-maven-dependency-scan.mjs';

const allowedLicenses = new Set([
  '0BSD',
  'Apache-2.0',
  'BSD-2-Clause',
  'BSD-3-Clause',
  'BlueOak-1.0.0',
  'EPL-2.0',
  'ISC',
  'MIT',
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
  ['Eclipse Public License v2.0', 'EPL-2.0'],
  ['EPL 2.0', 'EPL-2.0'],
  ['MIT License', 'MIT'],
]);

const pendingLicenseApproval = new Set(['MIT-0', 'The BSD License', 'BSD licence']);
const normalizeLicense = (license) => licenseAliases.get(license.trim()) ?? license.trim();
const compareSets = (actual, expected, label, failures) => {
  const actualSet = new Set(actual);
  const expectedSet = new Set(expected);
  const missing = [...expectedSet].filter((value) => !actualSet.has(value)).sort();
  const unexpected = [...actualSet].filter((value) => !expectedSet.has(value)).sort();
  if (missing.length > 0) failures.push(`${label} missing: ${missing.join(', ')}`);
  if (unexpected.length > 0) failures.push(`${label} unexpected: ${unexpected.join(', ')}`);
};

const dependencies = parseMavenDependencies(
  readFileSync('target/dependencies.txt', 'utf8'),
);
const sbom = parseCycloneDxSbom(JSON.parse(readFileSync('target/sbom/bom.json', 'utf8')));
const osv = parseOsvResults(JSON.parse(readFileSync('target/sbom/osv-results.json', 'utf8')));
const licenseReport = readFileSync('target/licenses/THIRD-PARTY.txt', 'utf8');
const expectedLicenseCount = Number(
  licenseReport.match(/^Lists of (\d+) third-party dependencies\.$/m)?.[1] ?? -1,
);
const licenseLines = licenseReport.split(/\r?\n/).filter((line) => line.startsWith('     ('));
const failures = [];

if (dependencies.length === 0) failures.push('Maven dependency resolution returned no coordinates');
if (expectedLicenseCount !== licenseLines.length) {
  failures.push(`license count mismatch: expected ${expectedLicenseCount}, found ${licenseLines.length}`);
}

const pendingLicenses = [];
for (const line of licenseLines) {
  const licensePrefix = line.match(/^\s+((?:\([^)]*\)\s*)+)/)?.[1];
  const licenses = licensePrefix
    ? [...licensePrefix.matchAll(/\(([^)]*)\)/g)].map((match) => normalizeLicense(match[1]))
    : [];
  const packageName = line.match(/\(([^()]+:[^()]+)\)\s+-/)?.[1] ?? line.trim();
  if (licenses.some((license) => allowedLicenses.has(license))) continue;
  if (licenses.some((license) => pendingLicenseApproval.has(license))) {
    pendingLicenses.push(`${packageName}: ${licenses.join(' OR ')}`);
  } else {
    failures.push(`${packageName}: no allowed or reviewed-pending license (${licenses.join(', ') || 'missing'})`);
  }
}

const mavenCoordinates = dependencies.map(({ coordinate }) => coordinate);
compareSets(sbom, mavenCoordinates, 'Maven SBOM coverage', failures);
compareSets(osv.maven, mavenCoordinates, 'Maven OSV coverage', failures);
for (const vulnerability of osv.vulnerabilities) {
  failures.push(`${vulnerability.package}: vulnerability ${vulnerability.id}`);
}

if (failures.length > 0) {
  console.error(failures.join('\n'));
  process.exit(1);
}

console.log(
  `Framework admission evidence passed: maven=${mavenCoordinates.length}, `
  + `sbom=${sbom.length}, osv=${osv.maven.length}, vulnerabilities=0`,
);
if (pendingLicenses.length > 0) {
  console.log('License approval pending before production dependency addition:');
  for (const pending of pendingLicenses) console.log(`  ${pending}`);
}
