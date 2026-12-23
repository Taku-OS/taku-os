#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Every first-party import in a Soong Java or Kotlin module must come from a library it declares.

A module that imports a class from another module of this tree without listing that module
in static_libs or libs fails only in the ROM build, which PR CI does not run. #335, for example,
moved the song recognition card onto org.agentos.design without adding taku-design-system
to TakuAssistant, and the Nightly stopped with 75 unresolved symbols.

This check reads every Android.bp, expands each module's srcs (globs, exclude_srcs, :filegroup
references) and indexes the classes and packages those sources declare. Each import of a class
that some module here declares must resolve to the module's own sources or to the modules it
declares in libs or static_libs, or to the static_libs merged into those (transitively); a
dependency's own libs are not exported. Imports of AOSP, AndroidX and
prebuilt classes are out of scope: no module here declares them. It reads files only; no
compiler, SDK or Soong is needed.

  python3 scripts/check_soong_deps.py [ROOT]
"""
from __future__ import annotations

import re
import sys
from dataclasses import dataclass, field
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
# Trees that hold no Android.bp of this project: dependencies, build output, test fixtures of
# upstream projects (their modules depend on AOSP, which this check cannot see).
SKIP_DIRS = {'node_modules', 'out', '.git', 'build', '.gradle'}
SKIP_PREFIXES = ('tests/fixtures/',)
# Module types that compile Java or Kotlin sources against their dependencies.
COMPILED = {'android_app', 'android_library', 'java_library', 'java_library_static', 'java_binary', 'android_test', 'java_test'}
SOURCE_SUFFIXES = ('.java', '.kt')


class BlueprintError(ValueError):
    pass


def parse_blueprint(text: str, path: str = 'Android.bp') -> list[tuple[str, dict, int]]:
    """The modules of one Android.bp as (type, properties, line). Variables and + are resolved."""
    tokens = list(_tokens(text, path))
    variables: dict[str, object] = {}
    modules: list[tuple[str, dict, int]] = []
    pos = 0

    def peek(offset=0):
        return tokens[pos + offset] if pos + offset < len(tokens) else ('eof', None, 0)

    def take(kind=None, value=None):
        nonlocal pos
        token = peek()
        if (kind and token[0] != kind) or (value is not None and token[1] != value):
            raise BlueprintError(f'{path}:{token[2]}: expected {value or kind}, found {token[1]!r}')
        pos += 1
        return token

    def expression():
        result = operand()
        while peek()[1] == '+':
            take()
            right = operand()
            if isinstance(result, list) and isinstance(right, list):
                result = result + right
            elif isinstance(result, str) and isinstance(right, str):
                result = result + right
            elif isinstance(result, dict) and isinstance(right, dict):
                result = {**result, **right}
            else:
                raise BlueprintError(f'{path}:{peek()[2]}: cannot add {type(result).__name__} and {type(right).__name__}')
        return result

    def operand():
        kind, value, line = peek()
        if kind == 'string':
            take()
            return value
        if kind == 'int':
            take()
            return value
        if value == '[':
            take()
            items = []
            while peek()[1] != ']':
                items.append(expression())
                if peek()[1] == ',':
                    take()
                elif peek()[1] != ']':
                    raise BlueprintError(f'{path}:{peek()[2]}: expected , or ] in a list')
            take(value=']')
            return items
        if value == '{':
            return mapping()
        if kind == 'ident':
            take()
            if value in ('true', 'false'):
                return value == 'true'
            if value not in variables:
                raise BlueprintError(f'{path}:{line}: unknown variable {value}')
            return variables[value]
        raise BlueprintError(f'{path}:{line}: unexpected {value!r}')

    def mapping():
        take(value='{')
        properties: dict[str, object] = {}
        while peek()[1] != '}':
            name = take('ident')[1]
            if peek()[1] not in (':', '='):
                raise BlueprintError(f'{path}:{peek()[2]}: expected : after {name}')
            take()
            properties[name] = expression()
            if peek()[1] == ',':
                take()
            elif peek()[1] != '}':
                raise BlueprintError(f'{path}:{peek()[2]}: expected , or }} after {name}')
        take(value='}')
        return properties

    while peek()[0] != 'eof':
        kind, name, line = take('ident')
        if peek()[1] == '=' or peek()[1] == '+=':
            operator = take()[1]
            value = expression()
            variables[name] = variables[name] + value if operator == '+=' else value
        elif peek()[1] == '{':
            modules.append((name, mapping(), line))
        else:
            raise BlueprintError(f'{path}:{line}: expected a module or an assignment after {name}')
    return modules


def _tokens(text: str, path: str):
    pattern = re.compile(r'''
        (?P<space>\s+) | (?P<line_comment>//[^\n]*) | (?P<block_comment>/\*.*?\*/)
        | (?P<string>"(?:[^"\\\n]|\\.)*") | (?P<raw>`[^`]*`)
        | (?P<int>-?\d+) | (?P<ident>[A-Za-z_][A-Za-z0-9_]*)
        | (?P<op>\+=|[{}\[\]:,=+])
    ''', re.S | re.X)
    pos, line = 0, 1
    while pos < len(text):
        match = pattern.match(text, pos)
        if not match:
            raise BlueprintError(f'{path}:{line}: unexpected character {text[pos]!r}')
        kind, value = match.lastgroup, match.group()
        if kind == 'string':
            yield 'string', bytes(value[1:-1], 'utf-8').decode('unicode_escape'), line
        elif kind == 'raw':
            yield 'string', value[1:-1], line
        elif kind == 'int':
            yield 'int', int(value), line
        elif kind == 'ident':
            yield 'ident', value, line
        elif kind == 'op':
            yield 'op', value, line
        line += value.count('\n')
        pos = match.end()


@dataclass
class Module:
    name: str
    kind: str
    path: Path            # the Android.bp
    line: int
    properties: dict
    sources: list[Path] = field(default_factory=list)
    missing: list[str] = field(default_factory=list)

    @property
    def where(self) -> str:
        return f'{self.path.as_posix()}:{self.line}'

    def deps(self, key: str) -> list[str]:
        return [name for name in _strings(self.properties.get(key)) if not name.startswith(':')]


def _strings(value) -> list[str]:
    return [item for item in value if isinstance(item, str)] if isinstance(value, list) else []


def _merged(properties: dict) -> dict:
    """[properties] with every branch of soong_config_variables folded in (lists united)."""
    merged = dict(properties)

    def fold(branch):
        if not isinstance(branch, dict):
            return
        for key, value in branch.items():
            if isinstance(value, list):
                merged[key] = _strings(merged.get(key)) + _strings(value)
            elif isinstance(value, dict):
                fold(value)

    fold(properties.get('soong_config_variables'))
    return merged


def blueprint_files(root: Path) -> list[Path]:
    found = []
    for path in sorted(root.rglob('Android.bp')):
        relative = path.relative_to(root)
        if any(part in SKIP_DIRS for part in relative.parts[:-1]):
            continue
        if relative.as_posix().startswith(SKIP_PREFIXES):
            continue
        found.append(path)
    return found


def load_modules(root: Path) -> dict[str, Module]:
    modules: dict[str, Module] = {}
    custom_types: dict[str, str] = {}
    parsed = []
    for path in blueprint_files(root):
        relative = path.relative_to(root)
        for kind, properties, line in parse_blueprint(path.read_text(encoding='utf-8'), relative.as_posix()):
            parsed.append((relative, kind, properties, line))
            if kind == 'soong_config_module_type' and isinstance(properties.get('name'), str):
                custom_types[properties['name']] = str(properties.get('module_type', ''))
    for relative, kind, properties, line in parsed:
        name = properties.get('name')
        if not isinstance(name, str) or kind == 'soong_config_module_type':
            continue
        modules[name] = Module(name, custom_types.get(kind, kind), relative, line, _merged(properties))
    for module in modules.values():
        if module.kind in COMPILED or module.kind == 'filegroup':
            module.sources = _expand(root, module, modules, set())
    return modules


def _expand(root: Path, module: Module, modules: dict[str, Module], seen: set[str]) -> list[Path]:
    """The source files of [module]: its srcs (globs and :filegroup references) minus exclude_srcs."""
    if module.name in seen:
        return []
    seen = seen | {module.name}
    base = root / module.path.parent
    files: list[Path] = []
    for pattern in _strings(module.properties.get('srcs')):
        if pattern.startswith(':'):
            group = modules.get(pattern[1:].split('{')[0])
            if group is not None and group.kind == 'filegroup':
                files.extend(_expand(root, group, modules, seen))
            continue   # a genrule or a module outside this tree: generated, not indexed
        if any(char in pattern for char in '*?['):
            files.extend(path for path in sorted(base.glob(pattern)) if path.is_file())
        elif (base / pattern).is_file():
            files.append(base / pattern)
        else:
            module.missing.append(pattern)
    excluded: set[Path] = set()
    for pattern in _strings(module.properties.get('exclude_srcs')):
        if any(char in pattern for char in '*?['):
            excluded.update(base.glob(pattern))
        else:
            excluded.add(base / pattern)
    unique = dict.fromkeys(path for path in files if path not in excluded)
    return list(unique)


PACKAGE = re.compile(r'^[ \t]*package[ \t]+([A-Za-z_][\w.]*)[ \t]*;?[ \t]*$', re.M)
IMPORT = re.compile(r'^[ \t]*import[ \t]+(?:static[ \t]+)?([A-Za-z_][\w.]*)(?:\.\*)?[ \t]*(?:as[ \t]+\w+[ \t]*)?;?[ \t]*$', re.M)
JAVA_TYPE = re.compile(r'^(?:(?:public|final|abstract|sealed|non-sealed|strictfp)\s+)*(?:class|interface|enum|record|@interface)\s+([A-Za-z_]\w*)', re.M)
KOTLIN_DECLARATION = re.compile(
    r'^(?:@\w+(?:\([^)]*\))?\s+)*(?:(?:public|internal|private|open|abstract|sealed|data|enum|annotation|inline|value|fun|inner|const|lateinit|expect|actual|tailrec|operator|infix|external|suspend)\s+)*'
    r'(?:class|interface|object|fun|val|var|typealias)\s+(?:<[^>]*>\s*)?(?:[A-Za-z_][\w.]*\.)?([A-Za-z_]\w*)', re.M)


@dataclass
class SourceFile:
    package: str
    declared: set[str]
    imports: list[tuple[str, int]]


def read_source(path: Path) -> SourceFile:
    text = path.read_text(encoding='utf-8', errors='replace')
    code = _without_comments(text)
    package_match = PACKAGE.search(code)
    package = package_match.group(1) if package_match else ''
    if path.suffix == '.java':
        declared = {path.stem} | set(JAVA_TYPE.findall(code))
    else:
        declared = set(KOTLIN_DECLARATION.findall(code))
        # Kotlin's file facade (top-level functions of Foo.kt are FooKt to Java callers).
        declared.add(path.stem + 'Kt')
    imports = [(match.group(1), code.count('\n', 0, match.start()) + 1) for match in IMPORT.finditer(code)]
    return SourceFile(package, declared, imports)


def _without_comments(text: str) -> str:
    """[text] with comments blanked (line breaks kept), so a commented-out import is not read."""
    def blank(match):
        value = match.group()
        return value if value[0] in '"\'' else re.sub(r'[^\n]', ' ', value)
    return re.sub(r'"(?:[^"\\\n]|\\.)*"|\'(?:[^\'\\\n]|\\.)*\'|//[^\n]*|/\*.*?\*/', blank, text, flags=re.S)


@dataclass
class Problem:
    module: Module
    source: Path
    line: int
    symbol: str
    providers: list[str]

    def describe(self, root: Path) -> str:
        source = self.source.relative_to(root).as_posix() if self.source.is_absolute() else self.source.as_posix()
        candidates = ', '.join(self.providers)
        return (f'{self.module.name} ({self.module.where}) imports {self.symbol} at {source}:{self.line}, '
                f'which only {candidates} provides; add it to static_libs')


def reachable(module: Module, modules: dict[str, Module]) -> set[str]:
    """[module] and the modules it compiles against.

    The classpath holds the module's direct libs and static_libs, and each of those brings the
    static_libs merged into its jar (transitively). A dependency's own libs are not exported, so a
    libs → libs chain gives nothing: the module must declare that library itself.
    """
    names = {module.name}
    stack = list(module.deps('libs')) + list(module.deps('static_libs'))
    while stack:
        name = stack.pop()
        if name in names:
            continue
        names.add(name)
        if name in modules:
            stack.extend(modules[name].deps('static_libs'))
    return names


def find_problems(modules: dict[str, Module], read=read_source) -> list[Problem]:
    compiled = [module for module in modules.values() if module.kind in COMPILED]
    sources: dict[Path, SourceFile] = {}
    for module in compiled:
        for path in module.sources:
            if path.suffix in SOURCE_SUFFIXES and path not in sources:
                sources[path] = read(path)
    # Which modules declare each package and each top-level class.
    package_owners: dict[str, set[str]] = {}
    class_owners: dict[str, set[str]] = {}
    for module in compiled:
        for path in module.sources:
            source = sources.get(path)
            if not source or not source.package:
                continue
            package_owners.setdefault(source.package, set()).add(module.name)
            for name in source.declared:
                class_owners.setdefault(f'{source.package}.{name}', set()).add(module.name)

    problems: list[Problem] = []
    for module in compiled:
        available = reachable(module, modules)
        for path in module.sources:
            source = sources.get(path)
            if not source:
                continue
            for symbol, line in source.imports:
                owners = _owners(symbol, package_owners, class_owners)
                if owners and not owners & available:
                    problems.append(Problem(module, path, line, symbol, sorted(owners)))
    return problems


def _owners(symbol: str, package_owners: dict[str, set[str]], class_owners: dict[str, set[str]]) -> set[str]:
    """The modules that provide [symbol] (a class, a nested class, a member or a package's *)."""
    parts = symbol.split('.')
    for end in range(len(parts), 0, -1):
        prefix = '.'.join(parts[:end])
        if prefix in class_owners:
            return class_owners[prefix]
    for end in range(len(parts), 0, -1):
        prefix = '.'.join(parts[:end])
        if prefix in package_owners:
            # A class of a package declared here that no module declares: generated (R, BuildConfig)
            # or not in this tree. Only a wildcard import of the package itself is checked.
            return package_owners[prefix] if end == len(parts) else set()
    return set()


def main(argv: list[str]) -> int:
    root = Path(argv[1]).resolve() if len(argv) > 1 else ROOT
    try:
        modules = load_modules(root)
    except BlueprintError as error:
        print(f'check_soong_deps: {error}', file=sys.stderr)
        return 1
    problems = find_problems(modules)
    missing = [(module, pattern) for module in modules.values() for pattern in module.missing]
    for module, pattern in missing:
        print(f'{module.name} ({module.where}) lists srcs "{pattern}", which does not exist', file=sys.stderr)
    for problem in problems:
        print(problem.describe(root), file=sys.stderr)
    if problems or missing:
        print(f'check_soong_deps: {len(problems)} undeclared module dependencies, {len(missing)} missing sources', file=sys.stderr)
        return 1
    compiled = sum(1 for module in modules.values() if module.kind in COMPILED)
    files = len({path for module in modules.values() if module.kind in COMPILED for path in module.sources})
    print(f'check_soong_deps: {compiled} modules, {files} source files: every first-party import is declared')
    return 0


if __name__ == '__main__':
    raise SystemExit(main(sys.argv))
