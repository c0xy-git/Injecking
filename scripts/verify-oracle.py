#!/usr/bin/env python3
"""Generated differential checks against a Java execution oracle.

Only this script's own bounded, file/network-free expressions are compiled/executed.
Public benchmark/application sources are never executed.
"""
import collections
import argparse
import hashlib
from importlib.machinery import SourceFileLoader
import json
from pathlib import Path
import random
import subprocess
import tempfile

large = SourceFileLoader('large_validation', str(Path(__file__).with_name('verify-large.py'))).load_module()
ROOT = large.ROOT
BASE = ROOT / 'work/large-validation'
SEED = 0x14_11_2026


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--seed', type=lambda s: int(s, 0), default=SEED)
    args = parser.parse_args()
    rng = random.Random(args.seed)
    fixtures = BASE / f'build/oracle-sources-{args.seed:08x}'
    output = Path(tempfile.mkdtemp(prefix='oracle-', dir=BASE / 'reports'))
    fixtures.mkdir(parents=True, exist_ok=True)
    probes = []
    kinds = {}
    ints = [-2147483648, -2147483647, -65536, -129, -1, 0, 1, 31, 32, 64, 127, 65536, 2147483646, 2147483647]
    floats = ['0.0f', '-0.0f', '0.1f', '-0.2f', '1.4E-45f', '1.17549435E-38f', '3.4028235E38f', '16777217.0f']
    longs = ['-9223372036854775808L', '9223372036854775807L', '-2147483649L', '2147483648L', '-1L', '0L', '1L', '63L', '64L']
    compares = ['==', '!=', '<', '<=', '>', '>=']
    for index in range(1200):
        name = f'OracleCase{index:04d}'
        category = ['int', 'long', 'float', 'mixed', 'string', 'containers', 'loops', 'allowlist'][index % 8]
        setup = ''
        if category == 'int':
            setup = f'int a={rng.choice(ints)}; int b={rng.choice(ints)};'
            def expression(depth):
                if not depth or rng.random() < .3:
                    return rng.choice(['a', 'b', str(rng.choice(ints))])
                op = rng.choice(['+', '-', '*', '<<', '>>', '>>>', '&', '|', '^', '/', '%'])
                right = str(rng.choice([-17, -1, 1, 3, 19])) if op in ['/', '%'] else expression(depth-1)
                return f'({expression(depth-1)} {op} {right})'
            condition = f'{expression(2)} {rng.choice(compares)} {expression(2)}'
        elif category == 'long':
            setup = f'long a={rng.choice(longs)}; long b={rng.choice(longs)};'
            op = rng.choice(['+', '-', '*', '<<', '>>', '>>>', '&', '|', '^'])
            condition = f'(a {op} b) {rng.choice(compares)} {rng.choice(longs)}'
        elif category == 'float':
            setup = f'float a={rng.choice(floats)}; float b={rng.choice(floats)};'
            condition = f'(a {rng.choice(["+", "-", "*", "/"])} b) {rng.choice(compares)} {rng.choice(floats)}'
        elif category == 'mixed':
            setup = f'long a={rng.choice(longs)}; float b={rng.choice(floats)};'
            condition = f'(a {rng.choice(["+", "-", "*", "/"])} b) {rng.choice(compares)} {rng.choice(floats)}'
        elif category == 'string':
            text = rng.choice(['QRS', 'abc def', '012345', '가나다'])
            setup = f'String text="{text}"; int index={rng.randrange(len(text))};'
            condition = f'text.charAt(index) {rng.choice(compares)} (char){rng.randrange(32, 200)}'
        if category not in ['containers', 'loops', 'allowlist']:
            code = setup + f'String value=({condition}) ? input : "fixed";'
        elif category == 'containers':
            mode = rng.randrange(4)
            if mode == 0:
                values = [rng.choice(['"fixed"', 'input']) for _ in range(4)]
                code = 'String[] values={' + ','.join(values) + '};'
                slot = rng.randrange(4)
                replacement = rng.choice(['input', '"fixed"'])
                code += f'values[{rng.randrange(4)}]={replacement}; String value=values[{slot}];'
            elif mode == 1:
                values = [rng.choice(['"fixed"', 'input']) for _ in range(4)]
                code = 'java.util.List<String> values=new java.util.ArrayList<>();' + ''.join(f'values.add({v});' for v in values)
                code += f'values.remove({rng.randrange(4)}); String value=values.get({rng.randrange(3)});'
            elif mode == 2:
                code = 'java.util.Map<String,String> values=new java.util.HashMap<>();'
                for _ in range(5):
                    value = rng.choice(['input', '"fixed"'])
                    code += f'values.put("key{rng.randrange(3)}",{value});'
                code += f'String value=values.get("key{rng.randrange(3)}");'
            else:
                initial = rng.choice(['input', '"fixed"'])
                added = rng.choice(['input', '"fixed"'])
                code = f'StringBuilder values=new StringBuilder({initial}); StringBuilder alias=values; alias.append({added}); String value=values.toString();'
        elif category == 'loops':
            count, target = rng.randrange(9), rng.randrange(9)
            initial = rng.choice(['input', '"fixed"'])
            mode = rng.randrange(4)
            if mode == 0:
                body = f'if(counter=={target}) value=input; else value="fixed";'
            elif mode == 1:
                body = 'if(flag) { value=input; continue; } value="fixed";'
            elif mode == 2:
                body = f'if(flag && counter=={target}) {{ value=input; break; }} value="fixed";'
            else:
                body = f'if(counter=={target}) {{ value=input; continue; }} value="fixed";'
            code = f'String value={initial}; for(int counter=0;counter<{count};counter++) {{ {body} }}'
        else:
            mode = rng.randrange(6)
            allowed = '("price".equals(input) || "title".equals(input))'
            if mode == 0:
                code = f'String value={allowed} ? input : "fixed";'
            elif mode == 1:
                code = f'String value; if({allowed}) value=input; else value="fixed";'
            elif mode == 2:
                code = f'String value={allowed} || flag ? input : "fixed";'
            elif mode == 3:
                code = f'String value=!{allowed} ? input : "fixed";'
            else:
                entry = '"users"' if mode == 4 else 'input'
                code = f'String choice=flag?"p":"u"; java.util.Map<String,String> values=java.util.Map.of("p","products","u",{entry}); String value=values.get(choice);'
        method = f'static String probe{index}(String input,boolean flag) {{ {code} return value; }}'
        probes.append(method)
        body = code + 'statement.executeQuery("SELECT * FROM products WHERE title=\'"+value+"\'");'
        (fixtures / (name + '.java')).write_text('import java.sql.*; class ' + name + ' { void inspect(Statement statement,String input,boolean flag) throws Exception { ' + body + ' } }')
        kinds[name] = category
    oracle = BASE / 'build/oracle-runtime'
    oracle.mkdir(parents=True, exist_ok=True)
    source = oracle / 'GeneratedOracle.java'
    batches = []
    for first in range(0, len(probes), 200):
        checks = ''.join(f'System.out.println("OracleCase{i:04d}="+(String.valueOf(probe{i}("__external_input_7c2d__",false)).contains("__external_input_7c2d__") || String.valueOf(probe{i}("__external_input_7c2d__",true)).contains("__external_input_7c2d__")));' for i in range(first, min(first+200,len(probes))))
        batches.append(f'static void batch{first}() {{ {checks} }}')
    calls = ''.join(f'batch{first}();' for first in range(0,len(probes),200))
    source.write_text('class GeneratedOracle { ' + '\n'.join(probes+batches) + ' public static void main(String[] args) { ' + calls + ' } }')
    subprocess.run(['javac', '--release', '17', '-encoding', 'UTF-8', '-d', str(oracle), str(source)], check=True)
    actual = subprocess.check_output(['java', '-cp', str(oracle), 'GeneratedOracle'], text=True)
    expected = {line.split('=')[0]: line.endswith('=true') for line in actual.splitlines()}
    (output / 'expected.json').write_text(json.dumps(expected, indent=2))
    result, report = large.scan('oracle', fixtures, output, 512)
    assert result['issues'] == 0 and result['scannedFiles'] == len(probes), result
    found = {Path(f['file']).stem for f in report['findings']}
    buckets = collections.defaultdict(list)
    for name, positive in expected.items():
        kind = ('truePositive' if name in found else 'falseNegative') if positive else ('falsePositive' if name in found else 'trueNegative')
        buckets[kind].append(name)
    scores = {key: len(buckets[key]) for key in ['truePositive', 'falseNegative', 'falsePositive', 'trueNegative']}
    summary = dict(seed=args.seed, cases=len(probes), kinds=dict(collections.Counter(kinds.values())), **scores,
                   casesByOutcome=buckets, project=result,
                   jarSha256=hashlib.sha256((ROOT/'build/injacking.jar').read_bytes()).hexdigest(),
                   note='Generated reachability diagnostic with Java as arithmetic/container oracle; this is not a production accuracy estimate.')
    (output / 'generator.py.txt').write_text(Path(__file__).read_text())
    (output / 'summary.json').write_text(json.dumps(summary, ensure_ascii=False, indent=2))
    (BASE / 'oracle-last-run.txt').write_text(str(output) + '\n')
    print('ORACLE', scores, 'SUMMARY', output/'summary.json')
    assert scores['falseNegative'] == 0, 'Generated Java oracle found missed input propagation'


if __name__ == '__main__':
    main()
