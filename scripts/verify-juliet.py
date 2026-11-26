#!/usr/bin/env python3
"""Independent source-only diagnostic on NIST Juliet Java 1.3 CWE-89.

Download the official ZIP into work/large-validation/build/juliet-java-1.3.zip.
This script verifies its published digest and extracts application test sources only.
It never builds or runs NIST code. The locally authored AST catalog helper is compiled.
"""
import collections
import hashlib
import json
from pathlib import Path
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
import zipfile

from importlib.machinery import SourceFileLoader
large = SourceFileLoader('large_validation', str(Path(__file__).with_name('verify-large.py'))).load_module()
ROOT = large.ROOT
BASE = ROOT / 'work/large-validation'
DIGEST = 'd985f4177c2bcd7b03455a05c1c8f2e755f55c9eb250accd052f05f877347e60'


def main():
    archive = BASE / 'build/juliet-java-1.3.zip'
    assert hashlib.sha256(archive.read_bytes()).hexdigest() == DIGEST, 'Unexpected archive digest'
    source = BASE / 'build/juliet-sources'
    labels = collections.defaultdict(set)
    records = 0
    with zipfile.ZipFile(archive) as zipped:
        for name in zipped.namelist():
            if not name.endswith('.java') or '/antbuild/' in name:
                continue
            if '/testcasesupport/' not in name and not Path(name).name.startswith('CWE89_SQL_Injection__'):
                continue
            assert not Path(name).is_absolute() and '..' not in Path(name).parts
            output = source / name
            output.parent.mkdir(parents=True, exist_ok=True)
            output.write_bytes(zipped.read(name))
        # Other CWE sections in the upstream manifest contain invalid XML. Parse each
        # complete CWE-89 testcase independently and require all selected records valid.
        manifest = zipped.read('Java/manifest.xml').decode('utf-8')
        for record in re.findall(r'<testcase>.*?</testcase>', manifest, re.S):
            if 'path="CWE89_SQL_Injection' not in record:
                continue
            records += 1
            case = ET.fromstring(record)
            for file in case.findall('file'):
                labels[file.attrib['path']].update(int(flaw.attrib['line']) for flaw in file.findall('flaw'))
    output = Path(tempfile.mkdtemp(prefix='juliet-', dir=BASE / 'reports'))
    classes = ROOT / 'build/validation-classes'
    classes.mkdir(parents=True, exist_ok=True)
    subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', str(classes), str(ROOT / 'scripts/SourceSinkCatalog.java')], check=True)
    with (output / 'catalog.tsv').open('w') as stream:
        subprocess.run(['java', '-Xmx512m', '-cp', str(classes), 'SourceSinkCatalog', str(source)], stdout=stream, check=True)
    result, report = large.scan('juliet', source, output, 512)
    assert result['scannedFiles'] == result['eligibleFiles'] and result['issues'] == 0, result
    flagged = {(Path(f['file']).name, f['line']) for f in report['findings']}
    positive, negative, unscored = set(), set(), set()
    for line in (output / 'catalog.tsv').read_text().splitlines():
        file, method, sink, first, last = line.split('\t')
        first, last = int(first), int(last)
        key = (file, first)
        if method.lower().startswith('good'):
            negative.add(key)
        elif method.lower().startswith('bad') and any(first <= loc <= last for loc in labels[file]):
            positive.add(key)
        else:
            unscored.add(key)
    tp, fn = positive & flagged, positive - flagged
    fp, tn = negative & flagged, negative - flagged
    result['groundTruth'] = dict(testcaseRecords=records, evaluationUnit='SQL call site: marked bad-method sink or good-method sink; shared/ambiguous contexts excluded',
        positiveSinks=len(positive), negativeSinks=len(negative), unscoredSinkSites=len(unscored),
        truePositive=len(tp), falseNegative=len(fn), falsePositive=len(fp), trueNegative=len(tn),
        precision=round(len(tp)/(len(tp)+len(fp)), 4), recall=round(len(tp)/len(positive), 4),
        falsePositiveRate=round(len(fp)/len(negative), 4),
        falseNegativeSites=sorted(fn), falsePositiveSites=sorted(fp),
        note='Subset diagnostic, not an official NIST result; source/helper entry lines are not treated as SQL sinks.')
    summary = dict(sourceUrl='https://samate.nist.gov/SARD/test-suites/111', archiveSha256=DIGEST,
                   jarSha256=hashlib.sha256((ROOT / 'build/injacking.jar').read_bytes()).hexdigest(), project=result)
    (output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2) + '\n')
    (BASE / 'juliet-last-run.txt').write_text(str(output) + '\n')
    print(json.dumps({k:v for k,v in result['groundTruth'].items() if not k.endswith('Sites')}, ensure_ascii=False, indent=2))
    print('SUMMARY', output / 'summary.json')


if __name__ == '__main__':
    main()
