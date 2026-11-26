#!/usr/bin/env python3
"""CLI exit-code and export integration checks; no inspected code is executed."""
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]


def main():
    parent = ROOT/'work/verification/build'
    parent.mkdir(parents=True,exist_ok=True)
    output = Path(tempfile.mkdtemp(prefix='cli-',dir=parent))
    jar = ROOT/'build/injacking.jar'
    checks=[]
    def run(name, args, expected):
        result=subprocess.run(['java','-Djava.awt.headless=true','-jar',str(jar)]+args,cwd=ROOT,text=True,capture_output=True,timeout=60)
        (output/(name+'.stdout.log')).write_text(result.stdout)
        (output/(name+'.stderr.log')).write_text(result.stderr)
        assert result.returncode==expected, (name,result.returncode,result.stderr[-1500:])
        checks.append(name)
    run('vulnerable',['--scan','samples/vulnerable','--json',str(output/'vulnerable.json'),'--html',str(output/'vulnerable.html')],1)
    report=json.loads((output/'vulnerable.json').read_text())
    assert len(report['findings'])==5 and len(report['scannedFiles'])==3 and not report['issues']
    run('safe',['--scan','samples/safe'],0)
    broken=output/'broken.xml';broken.write_text('<mapper><select>SELECT ${x}</mapper>')
    run('malformed',['--scan',str(broken),'--html',str(output/'incomplete.html')],2)
    assert '분석 알림' in (output/'incomplete.html').read_text()
    empty=output/'empty';empty.mkdir()
    run('empty',['--scan',str(empty)],2)
    existing=output/'existing.json';existing.write_text('KEEP EXISTING FILE')
    run('no-overwrite',['--scan','samples/safe','--json',str(existing)],2)
    assert existing.read_text()=='KEEP EXISTING FILE'
    run('help',['--help'],0)
    summary=dict(passed=len(checks),checks=checks,jarSha256=hashlib.sha256(jar.read_bytes()).hexdigest(),evidence=str(output.relative_to(ROOT)))
    (ROOT/'work/verification/final-cli.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2)+'\n')
    print('CLI Result:',len(checks),'passed')


if __name__=='__main__':
    main()
