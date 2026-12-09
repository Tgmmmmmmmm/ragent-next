import { createHash } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const defaultPaths = {
  dependencies: 'backend/target/sbom/dependencies.txt',
  sbom: 'backend/target/sbom/bom.json',
  osv: 'backend/target/sbom/osv-results.json',
  packageLock: 'frontend/package-lock.json',
};

export function parseJsonDocument(text, label) {
  try {
    return JSON.parse(text);
  } catch (error) {
    throw new Error(`${label} is not valid JSON`, { cause: error });
  }
}

export function parseMavenDependencies(text) {
  const coordinates = [];
  for (const line of text.split(/\r?\n/)) {
    const match = line.match(/^\s{3,}(\S+)\s/);
    if (!match) continue;
    const parts = match[1].split(':');
    if (parts.length < 5) continue;
    const version = parts.at(-2);
    const scope = parts.at(-1);
    coordinates.push({
      coordinate: `${parts[0]}:${parts[1]}:${version}`,
      scope,
    });
  }
  return coordinates;
}

export function parseCycloneDxSbom(sbom) {
  if (sbom?.bomFormat !== 'CycloneDX' || !Array.isArray(sbom.components)) {
    throw new Error('CycloneDX SBOM is missing bomFormat or components');
  }
  return sbom.components.map((component) => {
    if (!component.group || !component.name || !component.version) {
      throw new Error('CycloneDX component is missing group, name, or version');
    }
    const purlMatch = typeof component.purl === 'string'
      ? component.purl.match(/^pkg:maven\/([^/]+)\/([^@?]+)@([^?]+)/)
      : null;
    if (!purlMatch) {
      throw new Error(`CycloneDX component has no Maven purl: ${component.group}:${component.name}`);
    }
    const purlCoordinate = [
      decodeURIComponent(purlMatch[1]),
      decodeURIComponent(purlMatch[2]),
      decodeURIComponent(purlMatch[3]),
    ].join(':');
    const componentCoordinate = `${component.group}:${component.name}:${component.version}`;
    if (purlCoordinate !== componentCoordinate) {
      throw new Error(`CycloneDX purl mismatch: ${componentCoordinate} != ${purlCoordinate}`);
    }
    return componentCoordinate;
  });
}

export function parseOsvResults(osv) {
  if (!Array.isArray(osv?.results) || osv.results.length === 0) {
    throw new Error('OSV result is empty');
  }
  const maven = [];
  const npm = [];
  const vulnerabilities = [];
  for (const result of osv.results) {
    if (!Array.isArray(result.packages)) {
      throw new Error('OSV result entry is missing packages');
    }
    for (const entry of result.packages) {
      const pkg = entry.package;
      if (!pkg?.name || !pkg.version || !pkg.ecosystem) {
        throw new Error('OSV package is missing name, version, or ecosystem');
      }
      const coordinate = `${pkg.name}@${pkg.version}`;
      if (pkg.ecosystem === 'Maven') {
        maven.push(`${pkg.name}:${pkg.version}`);
      } else if (pkg.ecosystem === 'npm') {
        npm.push(coordinate);
      }
      for (const vulnerability of entry.vulnerabilities ?? []) {
        vulnerabilities.push({
          package: coordinate,
          id: vulnerability.id ?? 'unknown',
        });
      }
    }
  }
  return { maven, npm, vulnerabilities };
}

export function parseNpmLock(lock) {
  const packages = [];
  for (const [path, entry] of Object.entries(lock?.packages ?? {})) {
    if (!path || !entry.version) continue;
    const marker = 'node_modules/';
    const markerIndex = path.lastIndexOf(marker);
    const name = entry.name ?? (markerIndex >= 0 ? path.slice(markerIndex + marker.length) : path);
    packages.push(`${name}@${entry.version}`);
  }
  return packages;
}

function compareSets(actual, expected, label, failures) {
  const actualSet = new Set(actual);
  const expectedSet = new Set(expected);
  const missing = [...expectedSet].filter((item) => !actualSet.has(item)).sort();
  const unexpected = [...actualSet].filter((item) => !expectedSet.has(item)).sort();
  if (missing.length > 0) {
    failures.push(`${label} missing: ${missing.join(', ')}`);
  }
  if (unexpected.length > 0) {
    failures.push(`${label} unexpected: ${unexpected.join(', ')}`);
  }
}

export function validateDependencyScan({
  dependenciesText,
  sbom,
  osv,
  packageLock,
}) {
  const mavenDependencies = parseMavenDependencies(dependenciesText);
  if (mavenDependencies.length === 0) {
    throw new Error('Maven dependency resolution returned no coordinates');
  }
  const mavenCoordinates = mavenDependencies.map(({ coordinate }) => coordinate);
  const sbomCoordinates = parseCycloneDxSbom(sbom);
  const osvPackages = parseOsvResults(osv);
  const npmPackages = parseNpmLock(packageLock);
  if (npmPackages.length === 0) {
    throw new Error('npm lockfile returned no packages');
  }

  const failures = [];
  compareSets(sbomCoordinates, mavenCoordinates, 'Maven SBOM coverage', failures);
  compareSets(osvPackages.maven, mavenCoordinates, 'Maven OSV coverage', failures);
  compareSets(osvPackages.npm, npmPackages, 'npm OSV coverage', failures);
  for (const vulnerability of osvPackages.vulnerabilities) {
    failures.push(`${vulnerability.package}: vulnerability ${vulnerability.id}`);
  }
  if (failures.length > 0) {
    throw new Error(failures.join('\n'));
  }

  const sortedMavenCoordinates = [...mavenCoordinates].sort();
  return {
    maven: sortedMavenCoordinates.length,
    mavenCoordinates: sortedMavenCoordinates,
    mavenFingerprint: createHash('sha256')
      .update(sortedMavenCoordinates.join('\n'))
      .digest('hex'),
    npm: npmPackages.length,
    vulnerabilities: 0,
  };
}

export function loadDependencyScan(paths = defaultPaths) {
  return validateDependencyScan({
    dependenciesText: readFileSync(paths.dependencies, 'utf8'),
    sbom: parseJsonDocument(readFileSync(paths.sbom, 'utf8'), paths.sbom),
    osv: parseJsonDocument(readFileSync(paths.osv, 'utf8'), paths.osv),
    packageLock: parseJsonDocument(readFileSync(paths.packageLock, 'utf8'), paths.packageLock),
  });
}

function parseArguments(argv) {
  const paths = { ...defaultPaths };
  for (let index = 0; index < argv.length; index += 2) {
    const flag = argv[index];
    const value = argv[index + 1];
    if (!value || !flag.startsWith('--')) {
      throw new Error(`Invalid argument: ${flag ?? ''}`);
    }
    const key = flag.slice(2);
    if (!(key in paths)) {
      throw new Error(`Unknown argument: ${flag}`);
    }
    paths[key] = value;
  }
  return paths;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    const summary = loadDependencyScan(parseArguments(process.argv.slice(2)));
    console.log(
      `Dependency vulnerability scan passed: npm=${summary.npm}, `
      + `maven=${summary.maven}, vulnerabilities=${summary.vulnerabilities}, `
      + `mavenFingerprint=${summary.mavenFingerprint}`,
    );
    console.log('Maven coordinates:');
    for (const coordinate of summary.mavenCoordinates) {
      console.log(`  ${coordinate}`);
    }
  } catch (error) {
    console.error(`Dependency vulnerability scan failed: ${error.message}`);
    process.exitCode = 1;
  }
}
