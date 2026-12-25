#!/usr/bin/env python3
import copy
import importlib.util
import json
from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('controller', ROOT / 'scripts/cloud-builder-control.py')
c = importlib.util.module_from_spec(spec); spec.loader.exec_module(c)
WORKFLOW_PATH = ROOT / c.WORKFLOW
REQUEST = '14889d25-6301-48dc-9396-df0209e7c723'
ENV = {'OPERATION': 'status', 'REQUEST_ID': REQUEST, 'GITHUB_REPOSITORY': c.REPOSITORY,
       'GITHUB_REPOSITORY_ID': '1462376421', 'GITHUB_REPOSITORY_OWNER_ID': '242648642',
       'GITHUB_REF': 'refs/heads/main', 'GITHUB_EVENT_NAME': 'workflow_dispatch',
       'GITHUB_WORKFLOW_REF': c.REPOSITORY + '/' + c.WORKFLOW + '@refs/heads/main',
       'GITHUB_SHA': 'a'*40, 'GITHUB_RUN_ID': '123', 'GITHUB_RUN_ATTEMPT': '1',
       'GITHUB_ACTOR': 'jw-12138', 'GITHUB_TRIGGERING_ACTOR': 'jw-12138'}
LINK = 'https://www.googleapis.com/compute/v1/projects/' + c.PROJECT


def vm(status='RUNNING'):
    return {'id': c.INSTANCE_ID, 'name': c.INSTANCE, 'zone': LINK + '/zones/' + c.ZONE,
            'selfLink': LINK + c.INSTANCE_PATH, 'status': status,
            'networkInterfaces': [{'accessConfigs': [{'natIP': '93.184.216.34'}]}]}


def operation(status='DONE'):
    return {'name': 'operation-123', 'targetId': c.INSTANCE_ID, 'targetLink': LINK + c.INSTANCE_PATH,
            'zone': LINK + '/zones/' + c.ZONE, 'operationType': 'start', 'status': status}


def _strip_yaml_comment(value):
    in_single = False
    in_double = False
    for idx, ch in enumerate(value):
        if ch == "'" and not in_double:
            in_single = not in_single
        elif ch == '"' and not in_single:
            in_double = not in_double
        elif ch == '#' and not in_single and not in_double and (idx == 0 or value[idx - 1].isspace()):
            return value[:idx].rstrip()
    return value.strip()


def _unquote_yaml_scalar(value):
    value = _strip_yaml_comment(value)
    if len(value) >= 2 and value[0] == value[-1] and value[0] in ("'", '"'):
        return value[1:-1]
    return value


def _read_yaml_block(lines, i, parent_indent, marker):
    block = []
    while i < len(lines):
        raw = lines[i]
        stripped = raw.strip()
        if not stripped:
            if marker.startswith('|'):
                block.append('')
            i += 1
            continue
        if len(raw) - len(raw.lstrip(' ')) <= parent_indent:
            break
        block.append(stripped)
        i += 1
    return (' ' if marker.startswith('>') else '\n').join(block).strip(), i


def _read_yaml_map(lines, i, parent_indent):
    mapping = {}
    while i < len(lines):
        raw = lines[i]
        stripped = raw.strip()
        if not stripped or stripped.startswith('#'):
            i += 1
            continue
        if len(raw) - len(raw.lstrip(' ')) <= parent_indent:
            break
        key, sep, val = stripped.partition(':')
        if sep:
            mapping[key.strip()] = _unquote_yaml_scalar(val)
        i += 1
    return mapping, i


def _parse_workflow_jobs(text):
    lines = text.splitlines()
    jobs_start = next((idx + 1 for idx, line in enumerate(lines) if line.rstrip() == 'jobs:'), None)
    if jobs_start is None:
        raise ValueError('Workflow missing top-level jobs section')

    jobs, i, job_indent = {}, jobs_start, None
    while i < len(lines):
        raw, stripped = lines[i], lines[i].strip()
        if not stripped or stripped.startswith('#'):
            i += 1
            continue
        indent = len(raw) - len(raw.lstrip(' '))
        if indent == 0:
            break
        job_indent = indent if job_indent is None else job_indent
        if indent != job_indent or not stripped.endswith(':'):
            raise ValueError(f'Unexpected line under jobs: {raw!r}')
        job_name = stripped[:-1].strip()
        job = jobs[job_name] = {'if': None, 'permissions': {}, 'steps': []}
        i += 1

        field_indent = None
        while i < len(lines):
            raw, stripped = lines[i], lines[i].strip()
            if not stripped or stripped.startswith('#'):
                i += 1
                continue
            indent = len(raw) - len(raw.lstrip(' '))
            if indent <= job_indent:
                break
            field_indent = indent if field_indent is None else field_indent
            if indent != field_indent:
                i += 1
                continue
            key, sep, rest = stripped.partition(':')
            if not sep:
                raise ValueError(f'Invalid job field in {job_name}: {raw!r}')
            key, rest = key.strip(), rest.strip()
            i += 1

            if key == 'if':
                if rest in ('>', '>-', '>+', '|', '|-', '|+'):
                    expr, i = _read_yaml_block(lines, i, field_indent, rest)
                else:
                    expr = _unquote_yaml_scalar(rest)
                if expr.startswith('${{') and expr.endswith('}}'):
                    expr = expr[3:-2].strip()
                job['if'] = expr
            elif key == 'permissions' and not rest:
                job['permissions'], i = _read_yaml_map(lines, i, field_indent)
            elif key == 'steps' and not rest:
                step_indent = None
                while i < len(lines):
                    sraw, sstripped = lines[i], lines[i].strip()
                    if not sstripped or sstripped.startswith('#'):
                        i += 1
                        continue
                    sindent = len(sraw) - len(sraw.lstrip(' '))
                    if sindent <= field_indent:
                        break
                    step_indent = sindent if step_indent is None else step_indent
                    if sindent != step_indent or not sstripped.startswith('- '):
                        raise ValueError(f'Unexpected step entry in {job_name}: {sraw!r}')
                    step = {'env': {}}
                    job['steps'].append(step)
                    step_field_indent = step_indent + 2

                    def consume_step_field(entry_text, idx_pos):
                        fkey, fsep, frest = entry_text.partition(':')
                        if not fsep:
                            return idx_pos
                        fkey, frest = fkey.strip(), frest.strip()
                        if fkey == 'env' and not frest:
                            step['env'], idx_pos = _read_yaml_map(lines, idx_pos, step_field_indent)
                        elif fkey == 'run' and frest in ('>', '>-', '>+', '|', '|-', '|+'):
                            step['run'], idx_pos = _read_yaml_block(lines, idx_pos, step_field_indent, frest)
                        elif fkey in ('name', 'id', 'uses', 'run'):
                            step[fkey] = _unquote_yaml_scalar(frest)
                        return idx_pos

                    i = consume_step_field(sstripped[2:].strip(), i + 1)
                    while i < len(lines):
                        kraw, kstripped = lines[i], lines[i].strip()
                        if not kstripped or kstripped.startswith('#'):
                            i += 1
                            continue
                        kindent = len(kraw) - len(kraw.lstrip(' '))
                        if kindent <= step_indent:
                            break
                        i = consume_step_field(kstripped, i + 1) if kindent == step_field_indent else i + 1
    return jobs


_GHA_TOKEN_RE = re.compile(
    r"\s*(?:(?P<op>&&|\|\||==|!=|[!(),])|'(?P<str>(?:[^']|'')*)'|(?P<id>[A-Za-z_][A-Za-z0-9_.-]*))"
)


def _tokenize_gha_expr(expr):
    tokens = []
    pos = 0
    while pos < len(expr):
        if expr[pos].isspace():
            pos += 1
            continue
        match = _GHA_TOKEN_RE.match(expr, pos)
        if not match:
            raise ValueError(f'Unexpected syntax in GitHub Actions expression near: {expr[pos:]!r}')
        pos = match.end()
        if match.group('op') is not None:
            tokens.append(('OP', match.group('op')))
        elif match.group('str') is not None:
            tokens.append(('STR', match.group('str').replace("''", "'")))
        else:
            tokens.append(('ID', match.group('id')))
    return tokens


def _parse_gha_expr(expr):
    tokens = _tokenize_gha_expr(expr)
    pos = 0

    def peek():
        return tokens[pos] if pos < len(tokens) else None

    def consume(expected=None):
        nonlocal pos
        tok = peek()
        if tok is None:
            raise ValueError('Unexpected end of expression')
        if expected is not None and tok != expected:
            raise ValueError(f'Expected {expected}, got {tok}')
        pos += 1
        return tok

    def parse_or():
        node = parse_and()
        while peek() == ('OP', '||'):
            consume()
            node = ('or', node, parse_and())
        return node

    def parse_and():
        node = parse_not()
        while peek() == ('OP', '&&'):
            consume()
            node = ('and', node, parse_not())
        return node

    def parse_not():
        if peek() == ('OP', '!'):
            consume()
            return ('not', parse_not())
        return parse_cmp()

    def parse_cmp():
        node = parse_primary()
        tok = peek()
        if tok in (('OP', '=='), ('OP', '!=')):
            consume()
            right = parse_primary()
            return ('eq' if tok[1] == '==' else 'ne', node, right)
        return node

    def parse_primary():
        tok = peek()
        if tok is None:
            raise ValueError('Unexpected end of expression')
        if tok == ('OP', '('):
            consume()
            node = parse_or()
            consume(('OP', ')'))
            return node
        if tok[0] == 'STR':
            consume()
            return ('str', tok[1])
        if tok[0] == 'ID':
            consume()
            ident = tok[1]
            if peek() == ('OP', '('):
                consume()
                args = []
                if peek() != ('OP', ')'):
                    args.append(parse_or())
                    while peek() == ('OP', ','):
                        consume()
                        args.append(parse_or())
                consume(('OP', ')'))
                return ('call', ident, args)
            if ident.lower() == 'true':
                return ('bool', True)
            if ident.lower() == 'false':
                return ('bool', False)
            return ('ref', ident)
        raise ValueError(f'Unexpected token: {tok}')

    ast = parse_or()
    if pos != len(tokens):
        raise ValueError(f'Trailing tokens in expression: {tokens[pos:]}')
    return ast


def _eval_gha_expr(node, ctx):
    kind = node[0]
    if kind == 'or':
        return bool(_eval_gha_expr(node[1], ctx)) or bool(_eval_gha_expr(node[2], ctx))
    if kind == 'and':
        return bool(_eval_gha_expr(node[1], ctx)) and bool(_eval_gha_expr(node[2], ctx))
    if kind == 'not':
        return not bool(_eval_gha_expr(node[1], ctx))
    if kind in ('eq', 'ne'):
        left = _eval_gha_expr(node[1], ctx)
        right = _eval_gha_expr(node[2], ctx)
        equal = left.lower() == right.lower() if isinstance(left, str) and isinstance(right, str) else left == right
        return equal if kind == 'eq' else not equal
    if kind in ('str', 'bool'):
        return node[1]
    if kind == 'ref':
        if node[1] not in ctx:
            raise KeyError(f'Missing context value for {node[1]}')
        return ctx[node[1]]
    if kind == 'call':
        name = node[1].lower()
        args = [_eval_gha_expr(arg, ctx) for arg in node[2]]
        if name == 'fromjson':
            if len(args) != 1 or not isinstance(args[0], str):
                raise ValueError('fromJSON expects a single JSON string argument')
            return json.loads(args[0])
        if name == 'contains':
            if len(args) != 2:
                raise ValueError('contains expects two arguments')
            search, item = args
            if isinstance(search, list):
                return any(isinstance(entry, str) and entry.lower() == str(item).lower() for entry in search)
            if isinstance(search, str):
                return str(item).lower() in search.lower()
            raise ValueError(f'Unsupported contains search target: {type(search).__name__}')
        raise ValueError(f'Unsupported GitHub Actions function: {node[1]}')
    raise ValueError(f'Unknown AST node: {node!r}')


def _extract_actor_allowlists(node):
    found = {'github.actor': [], 'github.triggering_actor': []}

    def walk(cur):
        kind = cur[0]
        if kind == 'call' and cur[1].lower() == 'contains' and len(cur[2]) == 2:
            search_node, target_node = cur[2]
            if (target_node[0] == 'ref' and target_node[1] in found
                    and search_node[0] == 'call' and search_node[1].lower() == 'fromjson'
                    and len(search_node[2]) == 1 and search_node[2][0][0] == 'str'):
                parsed = json.loads(search_node[2][0][1])
                if isinstance(parsed, list):
                    found[target_node[1]].append(parsed)
            for arg in cur[2]:
                walk(arg)
        elif kind in ('or', 'and', 'eq', 'ne'):
            walk(cur[1])
            walk(cur[2])
        elif kind == 'not':
            walk(cur[1])
        elif kind == 'call':
            for arg in cur[2]:
                walk(arg)

    walk(node)
    return found


class ControlTests(unittest.TestCase):
    def test_ref_repo_and_workflow_are_bound(self):
        for field in ('GITHUB_REPOSITORY', 'GITHUB_REPOSITORY_ID', 'GITHUB_REPOSITORY_OWNER_ID',
                      'GITHUB_REF', 'GITHUB_EVENT_NAME', 'GITHUB_WORKFLOW_REF', 'REQUEST_ID',
                      'GITHUB_ACTOR', 'GITHUB_TRIGGERING_ACTOR'):
            with self.subTest(field=field), self.assertRaises(ValueError):
                c.request_context({**ENV, field: 'untrusted'})

    def test_authorized_actors_are_case_insensitive_and_strict(self):
        for actor in ('HotBlackTeaLatte', 'QuantVela', 'quantvela', 'jw-12138', 'karr77', 'programmerguys'):
            with self.subTest(actor=actor):
                ctx = c.request_context({**ENV, 'GITHUB_ACTOR': actor, 'GITHUB_TRIGGERING_ACTOR': actor})
                self.assertEqual(ctx['operation'], 'status')
        for actor, triggering in (('jw-12138', 'QuantVela'), ('programmerguys', 'HotBlackTeaLatte')):
            with self.subTest(rerun=(actor, triggering)):
                ctx = c.request_context({**ENV, 'GITHUB_ACTOR': actor, 'GITHUB_TRIGGERING_ACTOR': triggering})
                self.assertEqual(ctx['operation'], 'status')
        for bad in ('', 'untrusted-contributor', 'random-user'):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                c.request_context({**ENV, 'GITHUB_ACTOR': bad, 'GITHUB_TRIGGERING_ACTOR': 'jw-12138'})
            with self.subTest(bad_trigger=bad), self.assertRaises(ValueError):
                c.request_context({**ENV, 'GITHUB_ACTOR': 'jw-12138', 'GITHUB_TRIGGERING_ACTOR': bad})

    def test_workflow_contract_gates_both_jobs_and_wires_controller_env(self):
        jobs = _parse_workflow_jobs(WORKFLOW_PATH.read_text(encoding='utf-8'))
        self.assertEqual(set(jobs), {'control', 'sync-release'})
        self.assertEqual(jobs['sync-release']['permissions'], {'contents': 'write'})

        base_contexts = {
            'control': {
                'github.event_name': 'workflow_dispatch',
                'inputs.operation': 'status',
                'github.ref': 'refs/heads/main',
                'github.repository_id': '1462376421',
                'github.repository_owner_id': '242648642',
                'github.actor': 'jw-12138',
                'github.triggering_actor': 'jw-12138',
            },
            'sync-release': {
                'github.repository': c.REPOSITORY,
                'github.repository_id': '1462376421',
                'github.ref': 'refs/heads/main',
                'inputs.operation': 'sync-release',
                'github.actor': 'jw-12138',
                'github.triggering_actor': 'jw-12138',
            },
        }

        for job_name, base_ctx in base_contexts.items():
            expr = jobs[job_name]['if']
            self.assertIsNotNone(expr, f'{job_name} missing job-level if condition')
            ast = _parse_gha_expr(expr)

            # Both original and triggering actor checks must exist and stay in lockstep with AUTHORIZED_ACTORS.
            allowlists = _extract_actor_allowlists(ast)
            for field in ('github.actor', 'github.triggering_actor'):
                with self.subTest(job=job_name, allowlist_field=field):
                    self.assertEqual(len(allowlists[field]), 1, f'{job_name} must check {field} via contains(fromJSON(...))')
                    actors = allowlists[field][0]
                    self.assertTrue(all(isinstance(a, str) and a.strip() == a and a for a in actors))
                    normalized = [a.lower() for a in actors]
                    self.assertEqual(len(normalized), len(set(normalized)), f'Duplicate actors in {job_name} {field}')
                    self.assertEqual(frozenset(normalized), c.AUTHORIZED_ACTORS)

            # Every authorized operator is allowed (case-insensitively).
            for actor in (*sorted(c.AUTHORIZED_ACTORS), 'HotBlackTeaLatte', 'QuantVela'):
                with self.subTest(job=job_name, allowed_actor=actor):
                    self.assertTrue(_eval_gha_expr(ast, {**base_ctx, 'github.actor': actor, 'github.triggering_actor': actor}))

            # Allowed rerun by a different authorized operator.
            for original, rerunner in (('jw-12138', 'QuantVela'), ('HotBlackTeaLatte', 'programmerguys'), ('karr77', 'quantvela')):
                with self.subTest(job=job_name, rerun=(original, rerunner)):
                    self.assertTrue(_eval_gha_expr(ast, {**base_ctx, 'github.actor': original, 'github.triggering_actor': rerunner}))

            # Original and triggering actors are checked independently (including substring/prefix spoofs).
            for unauthorized in ('', 'untrusted-contributor', 'jw', 'jw-12138-evil', 'QuantVela2'):
                with self.subTest(job=job_name, bad_actor=unauthorized):
                    self.assertFalse(_eval_gha_expr(ast, {**base_ctx, 'github.actor': unauthorized, 'github.triggering_actor': 'jw-12138'}))
                with self.subTest(job=job_name, bad_triggering_actor=unauthorized):
                    self.assertFalse(_eval_gha_expr(ast, {**base_ctx, 'github.actor': 'jw-12138', 'github.triggering_actor': unauthorized}))
                with self.subTest(job=job_name, both_bad=unauthorized):
                    self.assertFalse(_eval_gha_expr(ast, {**base_ctx, 'github.actor': unauthorized, 'github.triggering_actor': unauthorized}))

        # Job operation/ref boundaries remain intact.
        self.assertFalse(_eval_gha_expr(_parse_gha_expr(jobs['control']['if']), {**base_contexts['control'], 'inputs.operation': 'sync-release'}))
        self.assertFalse(_eval_gha_expr(_parse_gha_expr(jobs['sync-release']['if']), {**base_contexts['sync-release'], 'inputs.operation': 'start'}))
        self.assertFalse(_eval_gha_expr(_parse_gha_expr(jobs['sync-release']['if']), {**base_contexts['sync-release'], 'github.ref': 'refs/heads/other'}))

        # Both controller steps in the control job wire the expected env vars around WIF auth.
        control_steps = jobs['control']['steps']
        auth_indices = [idx for idx, step in enumerate(control_steps) if step.get('uses', '').startswith('google-github-actions/auth@')]
        self.assertEqual(len(auth_indices), 1)
        controller_steps = [(idx, step) for idx, step in enumerate(control_steps) if 'scripts/cloud-builder-control.py' in step.get('run', '')]
        self.assertEqual(len(controller_steps), 2)
        (validate_idx, validate_step), (execute_idx, execute_step) = controller_steps
        self.assertLess(validate_idx, auth_indices[0])
        self.assertLess(auth_indices[0], execute_idx)

        expected_base_env = {
            'OPERATION': '${{ inputs.operation }}',
            'REQUEST_ID': '${{ inputs.request_id }}',
            'ENDPOINT_SEAL_PUBLIC_KEY': '${{ vars.TAKU_GCP_ENDPOINT_PUBLIC_KEY }}',
            'GITHUB_TRIGGERING_ACTOR': '${{ github.triggering_actor }}',
        }
        self.assertEqual(validate_step['run'], 'python3 scripts/cloud-builder-control.py --validate-only')
        self.assertEqual(validate_step['env'], expected_base_env)
        self.assertEqual(execute_step['run'], 'python3 scripts/cloud-builder-control.py')
        self.assertEqual(execute_step['env'], {**expected_base_env, 'GOOGLE_ACCESS_TOKEN': '${{ steps.auth.outputs.access_token }}'})

    def test_status_is_read_only_and_excludes_metadata(self):
        calls = []
        def api(*args):
            calls.append(args); return {**vm(), 'metadata': {'items': [{'key':'private', 'value':'never export'}]}}
        result = c.control(c.request_context(ENV), api)
        self.assertEqual(calls, [('GET', c.INSTANCE_PATH)])
        self.assertEqual(result['externalIp'], '93.184.216.34')
        self.assertNotIn('metadata', result)

    def test_wrong_vm_rejected_before_mutation(self):
        calls = []
        def api(*args):
            calls.append(args); return {**vm('TERMINATED'), 'id':'7'}
        with self.assertRaises(ValueError):
            c.control(c.request_context({**ENV,'OPERATION':'start'}), api)
        self.assertEqual(len(calls), 1)

    def test_start_polls_only_its_operation_and_posts_once(self):
        calls = []; replies = [vm('TERMINATED'), operation('RUNNING'), operation(), vm()]
        def api(*args):
            calls.append(args); return replies.pop(0)
        result = c.control(c.request_context({**ENV,'OPERATION':'start'}), api, sleep=lambda _:None)
        self.assertEqual(result['status'], 'RUNNING')
        self.assertEqual(calls, [('GET',c.INSTANCE_PATH), ('POST',c.INSTANCE_PATH+'/start',REQUEST),
                                ('GET','/zones/asia-east1-a/operations/operation-123'), ('GET',c.INSTANCE_PATH)])

    def test_wrong_operation_fails_without_further_queries(self):
        for key,value in [('targetId','7'),('targetLink',LINK+'/zones/asia-east1-a/instances/another'),
                          ('zone',LINK+'/zones/asia-east1-b'),('operationType','delete'),('error',{'code':1})]:
            replies = [vm('TERMINATED'), {**operation(),key:value}]; calls=[]
            def api(*args): calls.append(args); return replies.pop(0)
            with self.subTest(key=key), self.assertRaises(ValueError):
                c.control(c.request_context({**ENV,'OPERATION':'start'}),api)
            self.assertEqual(len(calls),2)

    def test_transition_and_ambiguous_address_rejected(self):
        with self.assertRaises(ValueError):
            c.control(c.request_context({**ENV,'OPERATION':'start'}),lambda *_:vm('STAGING'))
        value=vm();value['networkInterfaces']*=2
        with self.assertRaises(ValueError): c.control(c.request_context(ENV),lambda *_:value)

    def test_resource_links_cannot_escape(self):
        self.assertTrue(c.resource_link(c.BASE+c.INSTANCE_PATH,c.INSTANCE_PATH))
        for value in ['http://www.googleapis.com'+c.INSTANCE_PATH,
                      LINK+c.INSTANCE_PATH+'?override=1', LINK+c.INSTANCE_PATH+'#x',
                      'https://www.googleapis.com.attacker.invalid/compute/v1/projects/'+c.PROJECT+c.INSTANCE_PATH]:
            self.assertFalse(c.resource_link(value,c.INSTANCE_PATH))

    def test_seal_endpoint_redacts_public_ip(self):
        with self.assertRaises(ValueError):
            c.seal_endpoint(c.control(c.request_context(ENV), lambda *_: vm()), '')
        stopped = c.control(c.request_context({**ENV, 'OPERATION': 'stop'}), lambda *_: vm('TERMINATED'))
        sealed_stopped = c.seal_endpoint(stopped, '-----BEGIN PUBLIC KEY-----\ndummy\n-----END PUBLIC KEY-----')
        self.assertIsNone(sealed_stopped['externalIp'])
        self.assertIsNone(sealed_stopped['encryptedEndpoint'])


if __name__ == '__main__':unittest.main()
