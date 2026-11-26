#!/usr/bin/env python3
"""Collect matching-build validation results into a small offline report."""
from datetime import datetime, timezone, timedelta
import hashlib
import html
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'work/large-validation'


def read(path):
    return json.loads(path.read_text())


def selected(path, keys):
    return {key: path[key] for key in keys if key in path}


def main():
    jar_hash = hashlib.sha256((ROOT/'build/injacking.jar').read_bytes()).hexdigest()
    large_path = Path((BASE/'last-run.txt').read_text().strip())/'summary.json'
    juliet_path = Path((BASE/'juliet-last-run.txt').read_text().strip())/'summary.json'
    large, juliet = read(large_path), read(juliet_path)
    assert large['jarSha256'] == juliet['jarSha256'] == jar_hash, 'Run all suites against the current JAR first'
    assert {p['name'] for p in large['projects']} == {'mall', 'benchmark', 'synthetic', 'file-limit'}
    oracles = {}
    for path in sorted((BASE/'reports').glob('oracle-*/summary.json'), key=lambda p: p.stat().st_mtime):
        result = read(path)
        if result['jarSha256'] == jar_hash:
            oracles[result['seed']] = (path, result)
    assert len(oracles) >= 3, 'Three independent generator seeds are required'
    tests = (ROOT/'work/verification/final-tests.log').read_text()
    ui = (ROOT/'work/verification/final-ui.log').read_text()
    regression = re.search(r'Result: (\d+) passed, 0 failed', tests)
    ui_checks = re.search(r'UI Result: (\d+) passed', ui)
    assert regression and ui_checks and int(ui_checks[1]) == 18
    cli = read(ROOT/'work/verification/final-cli.json')
    assert cli['jarSha256'] == jar_hash and cli['passed'] == 6
    benchmark = next(p for p in large['projects'] if p['name']=='benchmark')['groundTruth']
    baseline_path = BASE/'baseline-metrics.json'
    baselines = read(baseline_path) if baseline_path.exists() else {}
    first = baselines.get('benchmarkInitial', {})
    recall_baseline = baselines.get('benchmarkAfterSinkCoverageFix', {})
    old_juliet = baselines.get('julietInitial', {})
    cases = BASE/'build/BenchmarkJava/src/main/java/org/owasp/benchmark/testcode'
    fp_cases = benchmark['casesByOutcome']['falsePositive']
    reflection = sum('ThingFactory.createThing' in (cases/(name+'.java')).read_text() for name in fp_cases)
    mall = next(p for p in large['projects'] if p['name']=='mall')
    score_keys = ['cases', 'positiveSinks', 'negativeSinks', 'truePositive', 'falsePositive', 'trueNegative', 'falseNegative', 'precision', 'recall', 'falsePositiveRate', 'evaluationUnit', 'note']
    timestamp = datetime.now(timezone(timedelta(hours=9))).isoformat(timespec='seconds')
    summary = dict(generatedAt=timestamp, jarSha256=jar_hash, runtime=large['runtime'], heapLimitMiB=large['heapLimitMiB'],
        checks=dict(regression=int(regression[1]), ui=int(ui_checks[1]), cli=cli['passed']),
        benchmark=dict(initial=selected(first,score_keys), afterSinkCoverageFix=selected(recall_baseline,score_keys), final=selected(benchmark,score_keys)),
        juliet=dict(initial=selected(old_juliet,score_keys), final=selected(juliet['project']['groundTruth'],score_keys)),
        generated=[dict(seed=seed, **selected(result, ['cases','kinds','truePositive','falsePositive','trueNegative','falseNegative']), report=str(path.relative_to(ROOT))) for seed,(path,result) in oracles.items()],
        projects=large['projects']+[juliet['project']],
        evidence=dict(large=str(large_path.relative_to(ROOT)), juliet=str(juliet_path.relative_to(ROOT))),
        remaining=[f'OWASP의 남은 오탐 {len(fp_cases)}개 중 {reflection}개는 reflection으로 구현체를 선택하는 사례입니다. 미확인 구현체를 안전하다고 가정하지 않았습니다.',
                   'NIST는 명시된 bad SQL 호출과 good 메서드 호출의 부분 집합 비교입니다. 공용·모호한 호출은 제외했습니다. 공개 메서드의 호출 문맥과 복잡한 객체 흐름에서 오탐이 남습니다.',
                   f'mall의 {mall["findings"]}건은 대부분 생성된 MyBatis criteria/order 구문입니다. 실제 취약점 수로 해석하지 않으며 호출부·허용 목록 확인이 필요합니다.',
                   '벤치마크와 생성 사례의 수치를 실제 서비스의 정확도로 일반화할 수 없습니다. 지원 범위 밖의 흐름에서는 미탐할 수 있습니다.',
                   '검사 대상의 소스만 읽었습니다. 제3자 프로젝트의 빌드·실행·수정은 하지 않았습니다. 생성 oracle은 이 검증 스크립트가 작성한 제한된 계산 코드만 실행합니다.'])
    output = ROOT/'outputs'
    output.mkdir(exist_ok=True)
    (output/'validation-summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
    def table(headers, rows):
        return '<table><thead><tr>'+''.join('<th>'+html.escape(str(h))+'</th>' for h in headers)+'</tr></thead><tbody>'+''.join('<tr>'+''.join('<td>'+html.escape(str(c))+'</td>' for c in row)+'</tr>' for row in rows)+'</tbody></table>'
    rows=[]
    for name,g in [('최초 검사기',first),('실행 지점 보완 후',recall_baseline),('최종',benchmark)]:
        if not g: continue
        rows.append([name,g['truePositive'],g['falseNegative'],g['falsePositive'],g['trueNegative'],f"{g['precision']*100:.2f}%",f"{g['falsePositiveRate']*100:.2f}%"])
    body='<h1>INJACKING 검증 결과</h1><p>'+html.escape(timestamp)+' · JDK 21 / macOS · CLI 규모 검증 힙 제한 512MiB</p>'
    body+='<h2>OWASP Benchmark SQLi</h2><p>정답 파일 504개: 취약 272개, 안전 232개. 파일 안에서 하나라도 탐지되면 양성으로 비교했습니다.</p>'
    body+=table(['상태','정탐','미탐','오탐','정상 판정','정밀도','오탐률'],rows)
    g=juliet['project']['groundTruth']
    body+='<h2>별도 검증</h2>'+table(['대상','범위','정탐','미탐','오탐','정상 판정'],[['NIST Juliet 부분 집합',f"위험 {g['positiveSinks']:,}곳 / 안전 {g['negativeSinks']:,}곳",g['truePositive'],g['falseNegative'],g['falsePositive'],g['trueNegative']]]+[[f"생성 seed {seed:x}",result['cases'],result['truePositive'],result['falseNegative'],result['falsePositive'],result['trueNegative']] for seed,(_,result) in oracles.items()])
    body+='<p>회귀 테스트 '+str(summary['checks']['regression'])+'개, Swing 통합 검증 '+str(summary['checks']['ui'])+'개, CLI 통합 검증 '+str(summary['checks']['cli'])+'개 통과.</p>'
    body+='<h2>프로젝트 규모와 실행</h2>'+table(['대상','파일','소스 줄','검토 후보','알림','검사 시간','최대 RSS MiB'],[[p['name'],f"{p['scannedFiles']:,}",f"{p['lines']:,}",f"{p['findings']:,}",p['issues'],str(p['scannerSeconds'])+'초',p['peakRssMiB']] for p in summary['projects']])
    body+='<p>file-limit의 알림 1개는 10,001개 입력에서 10,000개 제한을 정상 표시한 결과입니다. synthetic은 500개 모듈의 예상 4,000건과 파일별 결과가 모두 일치했습니다.</p>'
    body+='<h2>남은 범위</h2><ul>'+''.join('<li>'+html.escape(item)+'</li>' for item in summary['remaining'])+'</ul>'
    body+='<h2>재현 자료</h2><p><a href="validation-summary.json">통합 JSON</a> · <a href="../'+html.escape(summary['evidence']['large'])+'">규모 검증 원본</a> · <a href="../'+html.escape(summary['evidence']['juliet'])+'">NIST 비교 원본</a> · <a href="../aREADME.md">실행 설명</a></p>'
    body+='<p><a href="https://github.com/OWASP-Benchmark/BenchmarkJava">OWASP 원본</a> · <a href="https://samate.nist.gov/SARD/test-suites/111">NIST 원본</a> · <a href="https://github.com/macrozheng/mall">mall 원본</a></p><p class="hash">JAR SHA-256: '+jar_hash+'</p>'
    document='<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>INJACKING 검증 결과</title><style>body{max-width:1080px;margin:48px auto;padding:0 24px;font:15px/1.7 system-ui;color:#252525;background:#fafafa}h1{font-size:30px}h2{margin-top:36px;font-size:20px}table{border-collapse:collapse;width:100%;background:white;font-variant-numeric:tabular-nums}th,td{border-bottom:1px solid #ddd;padding:10px 12px;text-align:left}th{background:#eee}li{margin:8px 0}a{color:#222}.hash{font-size:12px;overflow-wrap:anywhere;color:#666}</style>'+body+'</html>'
    (output/'validation-report.html').write_text(document)
    print(output/'validation-report.html')


if __name__=='__main__':
    main()
