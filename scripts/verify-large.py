#!/usr/bin/env python3
"""Source-only scale validation. Third-party projects are never built or executed.

Prepare work/large-validation/build/BenchmarkJava and /mall from their public
repositories, then run this script after ./test.sh. Every run has separate reports.
The build/ container keeps test sources out of scans of INJACKING itself.
"""
import argparse
import collections
import csv
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
EXCLUDED = {'.git', '.svn', '.hg', '.idea', '.gradle', 'target', 'build', 'out', 'bin', 'node_modules', '.settings'}


def write(path, text):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding='utf-8')


def generate_project(root, modules):
    expected = {}
    module_names = []
    for index in range(modules):
        name = f'module{index:04d}'
        module_names.append(name)
        folder = root / name
        package = f'validation.{name}'
        unsafe = folder / 'src/main/java/validation/UnsafeRepository.java'
        safe = folder / 'src/main/java/validation/SafeRepository.java'
        mapper = folder / 'src/main/resources/ProductMapper.xml'
        write(unsafe, f'''package {package};
import java.sql.*;
public class UnsafeRepository {{
    void direct(Statement statement, String keyword) throws SQLException {{
        String sql = "SELECT * FROM products WHERE title='" + keyword + "'";
        statement.executeQuery(sql);
    }}
    void builder(Statement statement, String keyword) throws SQLException {{
        StringBuilder sql = new StringBuilder("SELECT * FROM products WHERE title='");
        sql.append(keyword).append("'");
        statement.executeQuery(sql.toString());
    }}
    void formatted(Statement statement, String keyword) throws SQLException {{
        String pattern = "SELECT * FROM products WHERE title='%s'";
        statement.executeQuery(String.format(pattern, keyword));
    }}
    void ordering(Statement statement, String sort) throws SQLException {{
        statement.executeQuery("SELECT * FROM products ORDER BY " + sort);
    }}
    void table(Statement statement, String table) throws SQLException {{
        statement.executeQuery("SELECT * FROM " + table);
    }}
}}
''')
        write(safe, f'''package {package};
import java.sql.*;
public class SafeRepository {{
    void bound(Connection connection, String keyword) throws SQLException {{
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM products WHERE title=?")) {{
            ps.setString(1, keyword);
            ps.executeQuery();
        }}
    }}
    void fixed(Statement statement) throws SQLException {{
        statement.executeQuery("SELECT * FROM products");
    }}
    void constants(Statement statement) throws SQLException {{
        String sql = "SELECT * " + "FROM products";
        statement.executeQuery(sql);
    }}
    void allowlist(Statement statement, String sort) throws SQLException {{
        String column = switch (sort) {{ case "price" -> "price"; default -> "title"; }};
        statement.executeQuery("SELECT * FROM products ORDER BY " + column);
    }}
}}
''')
        write(mapper, f'''<mapper namespace="{package}.ProductMapper">
  <select id="unsafeValue">SELECT * FROM products WHERE title='${{keyword}}'</select>
  <select id="unsafeSort">SELECT * FROM products ORDER BY ${{sort}} ${{direction}}</select>
  <select id="boundValue">SELECT * FROM products WHERE title=#{{keyword}}</select>
</mapper>
''')
        config = folder / 'src/main/resources/config.xml'
        write(config, '<configuration><version>${release}</version></configuration>\n')
        pom = folder / 'pom.xml'
        write(pom, f'<project><modelVersion>4.0.0</modelVersion><groupId>validation</groupId><artifactId>{name}</artifactId><version>1</version></project>\n')
        for path, count in ((unsafe, 5), (safe, 0), (mapper, 3), (config, 0), (pom, 0)):
            expected[str(path.resolve())] = count
    write(root / 'pom.xml', '<project><modelVersion>4.0.0</modelVersion><groupId>validation</groupId><artifactId>scale</artifactId><version>1</version><packaging>pom</packaging><modules>'
          + ''.join(f'<module>{name}</module>' for name in module_names) + '</modules></project>\n')
    expected[str((root / 'pom.xml').resolve())] = 0
    for name in ('build', 'target', 'node_modules', '.git'):
        write(root / name / 'Ignored.java', 'class Ignored { }')
    return expected


def inventory(root):
    paths = []
    for directory, names, files in os.walk(root, followlinks=False):
        names[:] = [name for name in names if name not in EXCLUDED]
        for name in files:
            path = Path(directory) / name
            if not path.is_symlink() and path.suffix.lower() in ('.java', '.xml'):
                paths.append(path)
    return dict(eligibleFiles=len(paths), javaFiles=sum(p.suffix.lower() == '.java' for p in paths),
                xmlFiles=sum(p.suffix.lower() == '.xml' for p in paths),
                lines=sum(p.read_bytes().count(b'\n') for p in paths), sourceBytes=sum(p.stat().st_size for p in paths))


def scan(name, source, output, heap):
    print(f'START {name}: {source}', flush=True)
    stdout, stderr, report_path = output / f'{name}.stdout.log', output / f'{name}.stderr.log', output / f'{name}.json'
    command = ['java', f'-Xmx{heap}m', '-Djava.awt.headless=true', '-jar', str(ROOT / 'build/injacking.jar'), '--scan', str(source), '--json', str(report_path)]
    started = time.monotonic()
    with stdout.open('w') as out, stderr.open('w') as err:
        process = subprocess.Popen(command, cwd=ROOT, stdout=out, stderr=err)
        usage = None
        if hasattr(os, 'wait4'):
            while True:
                waited, status, child_usage = os.wait4(process.pid, os.WNOHANG)
                if waited:
                    process.returncode = os.waitstatus_to_exitcode(status)
                    usage = child_usage
                    break
                if time.monotonic() - started > 240:
                    process.kill()
                    os.wait4(process.pid, 0)
                    raise TimeoutError(f'{name}: scan exceeded 240 seconds')
                time.sleep(0.02)
        else:
            process.wait(timeout=240)
    elapsed = time.monotonic() - started
    if not report_path.is_file():
        raise AssertionError(f'{name}: no report; exit={process.returncode}; inspect {stderr}')
    report = json.loads(report_path.read_text(encoding='utf-8'))
    assert process.returncode in (0, 1, 2), (name, process.returncode)
    assert not report['cancelled'], name
    rss_bytes = usage.ru_maxrss * (1 if platform.system() == 'Darwin' else 1024) if usage else None
    result = dict(name=name, **inventory(source), scannedFiles=len(report['scannedFiles']), findings=len(report['findings']),
                  issues=len(report['issues']), skipped=report['skippedFilesOrDirectories'],
                  scannerSeconds=round(report['durationMillis']/1000, 3), wallSeconds=round(elapsed, 3),
                  peakRssMiB=round(rss_bytes/(1024*1024), 1) if rss_bytes is not None else None,
                  exitCode=process.returncode, report=str(report_path.relative_to(ROOT)),
                  ruleCounts=dict(collections.Counter(f['ruleId'] for f in report['findings'])))
    if (source / '.git').is_dir() and name in ('mall', 'benchmark'):
        result['commit'] = subprocess.check_output(['git', '-C', str(source), 'rev-parse', 'HEAD'], text=True).strip()
    print(f'DONE {name}: {result["scannedFiles"]} files, {result["findings"]} findings, {result["issues"]} issues, {result["scannerSeconds"]}s', flush=True)
    return result, report


def score_benchmark(source, report):
    expected = {}
    with (source / 'expectedresults-1.2.csv').open() as stream:
        for row in csv.reader(line for line in stream if not line.startswith('#')):
            if row[1] == 'sqli':
                expected[row[0]] = row[2] == 'true'
    scanned = {Path(name).stem for name in report['scannedFiles'] if name.endswith('.java')}
    assert set(expected) <= scanned, 'Some labeled SQLi cases were not scanned'
    flagged = {Path(f['file']).stem for f in report['findings']}
    buckets = {'truePositive': [], 'falsePositive': [], 'trueNegative': [], 'falseNegative': []}
    for name, vulnerable in expected.items():
        key = ('truePositive' if name in flagged else 'falseNegative') if vulnerable else ('falsePositive' if name in flagged else 'trueNegative')
        buckets[key].append(name)
    counts = {key: len(value) for key, value in buckets.items()}
    tp, fp, tn, fn = [counts[key] for key in ('truePositive', 'falsePositive', 'trueNegative', 'falseNegative')]
    return dict(category='sqli / CWE-89', evaluationUnit='one labeled Java test-case file; any finding makes that case positive',
                cases=len(expected), **counts, precision=round(tp/(tp+fp), 4) if tp+fp else None,
                recall=round(tp/(tp+fn), 4) if tp+fn else None,
                falsePositiveRate=round(fp/(fp+tn), 4) if fp+tn else None,
                casesByOutcome=buckets,
                note='Diagnostic comparison with official expected labels, not an official OWASP scorecard or a production accuracy claim.')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--modules', type=int, default=500)
    parser.add_argument('--heap-mb', type=int, default=512)
    parser.add_argument('--only', nargs='+', choices=('mall', 'benchmark', 'synthetic', 'file-limit'), help='Limit an improvement iteration to selected corpora')
    args = parser.parse_args()
    if not 1 <= args.modules <= 1500:
        parser.error('--modules must be 1..1500 (below the 10,000-file cap)')
    base = ROOT / 'work/large-validation'
    projects = base / 'build'
    (base / 'reports').mkdir(parents=True, exist_ok=True)
    for name in ('BenchmarkJava', 'mall'):
        if not (projects / name / '.git').is_dir():
            parser.error(f'Missing public source checkout: {projects / name}')
    output = Path(tempfile.mkdtemp(prefix='run-', dir=base / 'reports'))
    generated = projects / f'synthetic-{args.modules}'
    selected = set(args.only or ('mall', 'benchmark', 'synthetic', 'file-limit'))
    expected = generate_project(generated, args.modules) if 'synthetic' in selected else {}
    summary = dict(runtime=subprocess.check_output(['java', '-version'], stderr=subprocess.STDOUT, text=True).strip(),
                   heapLimitMiB=args.heap_mb, jarSha256=hashlib.sha256((ROOT/'build/injacking.jar').read_bytes()).hexdigest(),
                   projects=[], outputDirectory=str(output.relative_to(ROOT)))
    for name, source in (('mall', projects/'mall'), ('benchmark', projects/'BenchmarkJava/src'), ('synthetic', generated)):
        if name not in selected:
            continue
        result, report = scan(name, source, output, args.heap_mb)
        assert result['scannedFiles'] == result['eligibleFiles'], (name, 'Incomplete traversal')
        assert result['issues'] == 0, (name, 'Analysis issues: inspect the JSON report')
        if name == 'benchmark':
            repository = projects/'BenchmarkJava'
            result['commit'] = subprocess.check_output(['git', '-C', str(repository), 'rev-parse', 'HEAD'], text=True).strip()
            result['scanScope'] = 'src/ only; historical reports in results/ are not application source'
            result['groundTruth'] = score_benchmark(repository, report)
            print('BENCHMARK', json.dumps({k:v for k,v in result['groundTruth'].items() if k != 'casesByOutcome'}, ensure_ascii=False), flush=True)
        if name == 'synthetic':
            actual = collections.Counter(f['file'] for f in report['findings'])
            mismatches = {path: dict(expected=count, actual=actual[path]) for path,count in expected.items() if actual[path] != count}
            unexpected = sorted(set(actual) - set(expected))
            result['groundTruth'] = dict(expectedFindings=sum(expected.values()), matchedFiles=len(expected)-len(mismatches),
                                       totalFiles=len(expected), mismatches=mismatches, unexpectedFiles=unexpected,
                                       note='Repeated known patterns test scale and consistency, not general-world accuracy.')
            assert not mismatches and not unexpected, result['groundTruth']
            assert result['skipped'] == 4, 'Generated/hidden directories were not excluded'
        summary['projects'].append(result)
        write(output/'summary.json', json.dumps(summary, ensure_ascii=False, indent=2))
    if 'file-limit' in selected:
        boundary = projects/'file-limit'
        boundary.mkdir(exist_ok=True)
        for i in range(10001):
            write(boundary/f'{i:05d}.xml', '<project/>\n')
        result, report = scan('file-limit', boundary, output, args.heap_mb)
        assert result['scannedFiles'] == 10000 and result['exitCode'] == 2, result
        assert any('10,000' in issue['message'] for issue in report['issues']), 'Missing file-limit disclosure'
        result['assertion'] = '10,001 eligible files -> 10,000 scanned, incomplete-scan issue, exit 2'
        summary['projects'].append(result)
    write(output/'summary.json', json.dumps(summary, ensure_ascii=False, indent=2))
    write(base/'last-run.txt', str(output.resolve())+'\n')
    print('SUMMARY', output/'summary.json', flush=True)


if __name__ == '__main__':
    main()
