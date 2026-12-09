import assert from 'node:assert/strict';
import test from 'node:test';

import {
  loadDependencyScan,
  parseJsonDocument,
  validateDependencyScan,
} from './check-maven-dependency-scan.mjs';

const dependenciesText = [
  'The following files have been resolved:',
  '   org.example:alpha:jar:1.0.0:compile -- module alpha',
  '   org.example:beta:jar:2.0.0:test -- module beta',
].join('\n');

const sbom = {
  bomFormat: 'CycloneDX',
  components: [
    supportedComponent('org.example', 'alpha', '1.0.0'),
    supportedComponent('org.example', 'beta', '2.0.0'),
  ],
};

const osv = {
  results: [{
    packages: [
      supportedOsvPackage('Maven', 'org.example:alpha', '1.0.0'),
      supportedOsvPackage('Maven', 'org.example:beta', '2.0.0'),
      supportedOsvPackage('npm', 'react', '19.3.1'),
    ],
  }],
};

const packageLock = {
  packages: {
    'node_modules/react': { version: '19.3.1' },
  },
};

function supportedComponent(group, name, version) {
  return {
    group,
    name,
    version,
    purl: `pkg:maven/${group}/${name}@${version}?type=jar`,
  };
}

function supportedOsvPackage(ecosystem, name, version) {
  return { package: { ecosystem, name, version } };
}

function validInput() {
  return {
    dependenciesText,
    sbom: structuredClone(sbom),
    osv: structuredClone(osv),
    packageLock: structuredClone(packageLock),
  };
}

test('rejects malformed JSON input', () => {
  assert.throws(() => parseJsonDocument('{', 'fixture'), /not valid JSON/);
});

test('rejects an empty OSV scan', () => {
  const input = validInput();
  input.osv.results = [];
  assert.throws(() => validateDependencyScan(input), /OSV result is empty/);
});

test('rejects empty Maven dependency resolution', () => {
  const input = validInput();
  input.dependenciesText = 'The following files have been resolved:';
  assert.throws(
    () => validateDependencyScan(input),
    /Maven dependency resolution returned no coordinates/,
  );
});

test('rejects a resolved Maven dependency omitted from the SBOM', () => {
  const input = validInput();
  input.sbom.components.pop();
  assert.throws(() => validateDependencyScan(input), /Maven SBOM coverage missing/);
});

test('rejects a Maven dependency omitted by OSV extraction', () => {
  const input = validInput();
  input.osv.results[0].packages.shift();
  assert.throws(() => validateDependencyScan(input), /Maven OSV coverage missing/);
});

test('rejects an npm dependency omitted by OSV extraction', () => {
  const input = validInput();
  input.osv.results[0].packages.pop();
  assert.throws(() => validateDependencyScan(input), /npm OSV coverage missing/);
});

test('rejects a reported vulnerability', () => {
  const input = validInput();
  input.osv.results[0].packages[0].vulnerabilities = [{ id: 'OSV-TEST-1' }];
  assert.throws(() => validateDependencyScan(input), /vulnerability OSV-TEST-1/);
});

test('rejects a missing scan result file', () => {
  assert.throws(
    () => loadDependencyScan({
      dependencies: 'missing-dependencies.txt',
      sbom: 'missing-bom.json',
      osv: 'missing-osv.json',
      packageLock: 'missing-package-lock.json',
    }),
    /ENOENT/,
  );
});
