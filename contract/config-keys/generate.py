#!/usr/bin/env python3
"""Config key inventory for the four Floci emulators, and the floci-core key mapping table.

Reads each emulator's @ConfigMapping interfaces straight from git (default ref: origin/main),
so the working tree of the emulator repos is never touched. Python 3 standard library only.

    python3 -I generate.py            # regenerate dumps/, core-relevant.md and config-keys.md
    python3 -I generate.py --check    # regenerate in memory, diff against the files on disk,
                                      # exit 1 on any drift
    python3 -I generate.py --fetch    # run `git fetch -q origin` in each repo first

Options: --root DIR (directory holding floci-aws, floci-az, floci-gcp, floci-oci; default
$FLOCI_ROOT or the directory holding this floci-core checkout), --ref REF (default origin/main).
"""

import argparse
import difflib
import os
import re
import subprocess
import sys
from dataclasses import dataclass, field

HERE = os.path.dirname(os.path.abspath(__file__))

EMULATORS = {
    # name: (repo directory, java package path, env var prefix)
    "aws": ("floci-aws", "io/floci/aws", "FLOCI_"),
    "az": ("floci-az", "io/floci/az", "FLOCI_AZ_"),
    "gcp": ("floci-gcp", "io/floci/gcp", "FLOCI_GCP_"),
    "oci": ("floci-oci", "io/floci/oci", "FLOCI_OCI_"),
}
EMU_ORDER = ["aws", "az", "gcp", "oci"]


# --------------------------------------------------------------------------------------------
# git access
# --------------------------------------------------------------------------------------------

class Repo:
    def __init__(self, path, ref):
        self.path = path
        self.ref = ref
        self._cache = {}
        self.revision = self.git("rev-parse", ref + "^{commit}").stdout.strip()

    def git(self, *args, check=True):
        res = subprocess.run(["git", "-C", self.path, *args], capture_output=True, text=True)
        if check and res.returncode != 0:
            raise SystemExit(f"git {' '.join(args)} failed in {self.path}: {res.stderr.strip()}")
        return res

    def sha(self):
        return self.revision

    def show(self, path):
        if path not in self._cache:
            self._cache[path] = self.git("show", f"{self.revision}:{path}").stdout
        return self._cache[path]

    def grep_files(self, pattern, *pathspec):
        res = self.git("grep", "-l", "-E", pattern, self.revision, "--", *pathspec, check=False)
        out = []
        for line in res.stdout.splitlines():
            out.append(line.split(":", 1)[1])
        return out

    def grep_lines(self, pattern, *pathspec):
        """Returns (path, line_no, text) for each match of an extended regex."""
        res = self.git("grep", "-n", "-E", pattern, self.revision, "--", *pathspec, check=False)
        out = []
        for line in res.stdout.splitlines():
            _, path, no, text = line.split(":", 3)
            out.append((path, int(no), text))
        return out


# --------------------------------------------------------------------------------------------
# Java lexer (comments dropped, line numbers kept)
# --------------------------------------------------------------------------------------------

@dataclass
class Tok:
    kind: str   # id, str, num, sym
    text: str
    line: int


def lex(src):
    toks = []
    i, n, line = 0, len(src), 1
    while i < n:
        c = src[i]
        if c == "\n":
            line += 1
            i += 1
        elif c.isspace():
            i += 1
        elif src.startswith("//", i):
            j = src.find("\n", i)
            i = n if j < 0 else j
        elif src.startswith("/*", i):
            j = src.find("*/", i + 2)
            j = n if j < 0 else j + 2
            line += src.count("\n", i, j)
            i = j
        elif src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            toks.append(Tok("str", src[i + 3:j - 3], line))
            line += src.count("\n", i, j)
            i = j
        elif c in "\"'":
            j = i + 1
            buf = []
            while j < n and src[j] != c:
                if src[j] == "\\" and j + 1 < n:
                    esc = src[j + 1]
                    buf.append({"n": "\n", "t": "\t", "r": "\r", "0": "\0"}.get(esc, esc))
                    j += 2
                else:
                    buf.append(src[j])
                    j += 1
            toks.append(Tok("str" if c == '"' else "chr", "".join(buf), line))
            i = j + 1
        elif c.isalpha() or c in "_$":
            j = i
            while j < n and (src[j].isalnum() or src[j] in "_$"):
                j += 1
            toks.append(Tok("id", src[i:j], line))
            i = j
        elif c.isdigit():
            j = i
            while j < n and (src[j].isalnum() or src[j] in "._"):
                j += 1
            toks.append(Tok("num", src[i:j], line))
            i = j
        else:
            toks.append(Tok("sym", c, line))
            i += 1
    return toks


# --------------------------------------------------------------------------------------------
# Java structure: types and interface methods
# --------------------------------------------------------------------------------------------

TYPE_KW = {"interface", "enum", "class", "record"}
MODIFIERS = {"public", "private", "protected", "static", "default", "abstract", "final",
             "sealed", "non", "strictfp", "synchronized", "native", "transient", "volatile"}


@dataclass
class Annotation:
    name: str
    args: list  # tokens inside the parentheses


@dataclass
class Method:
    name: str
    type: str
    line: int
    annotations: dict


@dataclass
class TypeDecl:
    kind: str
    name: str
    file: str
    line: int
    parent: "TypeDecl" = None
    extends: list = field(default_factory=list)
    methods: list = field(default_factory=list)
    children: dict = field(default_factory=dict)
    config_prefix: str = None
    enum_constants_done: bool = False

    @property
    def qualname(self):
        return f"{self.parent.qualname}.{self.name}" if self.parent else self.name


def match_close(toks, i, open_s, close_s):
    """toks[i] is open_s; returns the index of its matching close_s."""
    depth = 0
    for j in range(i, len(toks)):
        t = toks[j]
        if t.kind == "sym":
            if t.text == open_s:
                depth += 1
            elif t.text == close_s:
                depth -= 1
                if depth == 0:
                    return j
    raise ValueError(f"unbalanced {open_s} at line {toks[i].line}")


def parse_annotations(toks, i):
    anns = {}
    while i < len(toks) and toks[i].text == "@" and not (
            i + 1 < len(toks) and toks[i + 1].text == "interface"):
        j = i + 1
        name = toks[j].text
        j += 1
        while j + 1 < len(toks) and toks[j].text == "." and toks[j + 1].kind == "id":
            name = toks[j + 1].text
            j += 2
        args = []
        if j < len(toks) and toks[j].text == "(":
            k = match_close(toks, j, "(", ")")
            args = toks[j + 1:k]
            j = k + 1
        anns[name] = Annotation(name, args)
        i = j
    return i, anns


def type_text(toks):
    out = ""
    for t in toks:
        if t.text == ",":
            out += ", "
        elif out and out[-1].isalnum() and (t.text[0].isalnum() or t.text[0] in "_$"):
            out += " " + t.text
        else:
            out += t.text
    return out


def parse_type_body(toks, s, e, decl, file, types):
    """Parses members between toks[s] and toks[e] (exclusive), the body of decl."""
    i = s
    while i < e:
        if toks[i].text == ";":
            i += 1
            continue
        i, anns = parse_annotations(toks, i)
        mods = set()
        while i < e and toks[i].text in MODIFIERS:
            mods.add(toks[i].text)
            i += 1
        if i >= e:
            break
        is_ann_decl = toks[i].text == "@" and i + 1 < e and toks[i + 1].text == "interface"
        if toks[i].text in TYPE_KW or is_ann_decl:
            i = parse_type_decl(toks, i + (1 if is_ann_decl else 0), file, types, decl, anns)
            continue
        if decl and decl.kind == "enum" and not decl.enum_constants_done:
            # enum constants run until the first ';' (or the end of the body)
            j = i
            while j < e and toks[j].text != ";":
                if toks[j].text in "({":
                    j = match_close(toks, j, toks[j].text, ")" if toks[j].text == "(" else "}")
                j += 1
            decl.enum_constants_done = True
            i = j + 1
            continue
        # a field, method or initializer: read up to ';' or a top-level '{'
        j = i
        paren = angle = 0
        while j < e:
            t = toks[j].text
            if t == "(":
                paren += 1
            elif t == ")":
                paren -= 1
            elif t == "<":
                angle += 1
            elif t == ">":
                angle -= 1
            elif paren == 0 and t in ";{":
                break
            j += 1
        stmt = toks[i:j]
        if j < e and toks[j].text == "{":
            j = match_close(toks, j, "{", "}")
        if (decl and decl.kind == "interface" and j < e and toks[j].text == ";"
                and not mods & {"default", "static", "private"}
                and not any(t.text == "=" for t in stmt)):
            add_interface_method(stmt, anns, decl)
        i = j + 1


def add_interface_method(stmt, anns, decl):
    pi = next((k for k, t in enumerate(stmt) if t.text == "("), None)
    if pi is None or pi < 2:
        return
    params = stmt[pi + 1:match_close(stmt, pi, "(", ")")]
    if params:
        return  # a mapping method takes no parameters
    head = stmt[:pi]
    if head and head[0].text == "<":  # generic method type parameters
        head = head[match_close(head, 0, "<", ">") + 1:]
    name_tok = head[-1]
    decl.methods.append(Method(name_tok.text, type_text(head[:-1]), name_tok.line, anns))


def parse_type_decl(toks, i, file, types, parent, anns):
    kind = toks[i].text
    name_tok = toks[i + 1]
    decl = TypeDecl(kind, name_tok.text, file, name_tok.line, parent)
    if "ConfigMapping" in anns:
        decl.config_prefix = annotation_kv(anns["ConfigMapping"]).get("prefix", "")
    j = i + 2
    if j < len(toks) and toks[j].text == "<":
        j = match_close(toks, j, "<", ">") + 1
    if kind == "record" and toks[j].text == "(":
        j = match_close(toks, j, "(", ")") + 1
    ext = []
    mode = None
    while toks[j].text != "{":
        t = toks[j]
        if t.text in ("extends", "implements", "permits"):
            mode = t.text
        elif t.text == "<":
            j = match_close(toks, j, "<", ">")
        elif t.kind == "id" and mode == "extends" and toks[j + 1].text != ".":
            ext.append(t.text)
        j += 1
    decl.extends = ext if kind == "interface" else []
    close = match_close(toks, j, "{", "}")
    if parent is not None:
        parent.children[decl.name] = decl
    types.append(decl)
    parse_type_body(toks, j + 1, close, decl, file, types)
    return close + 1


def parse_file(src, file):
    toks = lex(src)
    types = []
    i = 0
    while i < len(toks):
        i0 = i
        i, anns = parse_annotations(toks, i)
        while i < len(toks) and toks[i].text in MODIFIERS:
            i += 1
        if i < len(toks) and toks[i].text in TYPE_KW and i + 1 < len(toks) and toks[i + 1].kind == "id":
            i = parse_type_decl(toks, i, file, types, None, anns)
        elif i == i0:
            i += 1
    return types


def annotation_kv(ann):
    """Returns {key: value} for an annotation; a lone value is stored under 'value'."""
    out = {}
    toks = ann.args
    if not toks:
        return out
    if len(toks) >= 2 and toks[0].kind == "id" and toks[1].text == "=":
        k = 0
        while k < len(toks):
            key = toks[k].text
            k += 2
            start = k
            while k < len(toks) and toks[k].text != ",":
                k += 1
            out[key] = const_value(toks[start:k])
            k += 1
    else:
        out["value"] = const_value(toks)
    return out


def const_value(toks):
    """Evaluates a string constant expression ("a" + "b"); anything else is kept as source text
    wrapped in <...> so it stands out in the dump."""
    if toks and all(t.kind == "str" or t.text == "+" for t in toks) and toks[0].kind == "str":
        return "".join(t.text for t in toks if t.kind == "str")
    return "<" + type_text(toks) + ">"


# --------------------------------------------------------------------------------------------
# Property names
# --------------------------------------------------------------------------------------------

def kebab(name):
    """SmallRye's default KEBAB_CASE naming (StringUtil.skewer): a dash before an upper-case
    letter that follows a lower-case letter or digit, or that starts a new word after an
    acronym; digits stay attached to the preceding word."""
    out = []
    for k, c in enumerate(name):
        if c.isupper():
            prev = name[k - 1] if k else ""
            nxt = name[k + 1] if k + 1 < len(name) else ""
            if k and (prev.islower() or prev.isdigit() or (prev.isupper() and nxt.islower())):
                out.append("-")
            out.append(c.lower())
        else:
            out.append(c)
    return "".join(out)


def env_name(prefix, key):
    """The environment variable form: non-alphanumerics become '_', upper-cased. Map key
    placeholders are kept as '*'."""
    return prefix + re.sub(r"[^A-Za-z0-9*]", "_", key).upper()


LEAF_GENERICS = {"Optional", "OptionalInt", "OptionalLong", "OptionalDouble"}


def split_generic(t):
    """'Map<String, Foo>' -> ('Map', ['String', 'Foo'])."""
    m = re.match(r"^([\w.]+)\s*<(.*)>$", t.strip())
    if not m:
        return t.strip(), []
    args, depth, cur = [], 0, ""
    for c in m.group(2):
        if c == "<":
            depth += 1
        elif c == ">":
            depth -= 1
        if c == "," and depth == 0:
            args.append(cur.strip())
            cur = ""
        else:
            cur += c
    args.append(cur.strip())
    return m.group(1), args


@dataclass
class Key:
    name: str        # property name without the prefix
    type: str
    default: str     # None when no @WithDefault
    file: str
    line: int
    flags: list


class Model:
    def __init__(self, types):
        self.types = types
        self.by_simple = {}
        for t in types:
            self.by_simple.setdefault(t.name, []).append(t)
        self.warnings = []

    def resolve(self, simple, scope):
        simple = simple.split(".")[-1]
        s = scope
        while s is not None:
            if simple in s.children:
                return s.children[simple]
            if s.name == simple:
                return s
            s = s.parent
        cands = self.by_simple.get(simple, [])
        if len(cands) == 1:
            return cands[0]
        if len(cands) > 1:
            self.warnings.append(f"ambiguous type {simple} from {scope.qualname}")
            return cands[0]
        return None

    def all_methods(self, iface, seen=None):
        seen = seen or set()
        if iface.qualname in seen:
            return []
        seen.add(iface.qualname)
        out = []
        for sup in iface.extends:
            st = self.resolve(sup, iface.parent or iface)
            if st is not None and st.kind == "interface":
                out.extend(self.all_methods(st, seen))
            elif st is None:
                raise ValueError(f"unresolved inherited interface {sup} in {iface.file}")
        # A covariant group or a redeclared default replaces the inherited method.
        methods = {m.name: (owner, m) for owner, m in out}
        methods.update({m.name: (iface, m) for m in iface.methods})
        return list(methods.values())

    def walk(self, iface, path, out, flags=(), stack=()):
        if iface.qualname in stack:
            self.warnings.append(f"recursive group {iface.qualname} at {path}")
            return
        stack = stack + (iface.qualname,)
        for owner, m in self.all_methods(iface):
            anns = m.annotations
            seg = kebab(m.name)
            if "WithName" in anns:
                seg = annotation_kv(anns["WithName"]).get("value", seg)
            if "WithParentName" in anns:
                seg = ""
            mflags = list(flags)
            if "Deprecated" in anns:
                mflags.append("deprecated")
            for extra in ("WithConverter", "WithDefaults", "WithUnnamedKey", "WithKeys"):
                if extra in anns:
                    mflags.append("@" + extra)
            default = None
            if "WithDefault" in anns:
                default = annotation_kv(anns["WithDefault"]).get("value")
            base = ".".join(p for p in (path, seg) if p)
            if default is not None and self.group_of(
                    (split_generic(m.type)[1] or [m.type])[-1], owner) is not None:
                # @WithDefault on a group (for example @WithDefault("") on a List of groups)
                mflags.append(f'group-default="{default}"')
                default = None
            self.leaf_or_group(owner, m, m.type, base, default, mflags, out, stack)

    def group_of(self, t, scope):
        if t[:1].islower() or t in ("String",):
            return None
        g = self.resolve(split_generic(t)[0], scope)
        return g if g is not None and g.kind == "interface" else None

    def leaf_or_group(self, owner, m, t, base, default, flags, out, stack):
        raw, args = split_generic(t)
        simple = raw.split(".")[-1]
        if simple == "Optional" and args:
            g = self.group_of(args[0], owner)
            if g is not None:
                self.walk(g, base, out, flags + ["in-optional-group"], stack)
                return
            out.append(Key(base, t, default, owner.file, m.line, flags))
            return
        if simple == "Map" and len(args) == 2:
            g = self.group_of(args[1], owner)
            if g is not None:
                self.walk(g, f"{base}.*" if base else "*", out, flags + ["map-group"], stack)
                return
            out.append(Key(f"{base}.*" if base else "*", t, default, owner.file, m.line, flags))
            return
        if simple in ("List", "Set") and args:
            g = self.group_of(args[0], owner)
            if g is not None:
                self.walk(g, f"{base}[*]", out, flags + ["list-group"], stack)
                return
        g = self.group_of(t, owner) if not args else None
        if g is not None:
            self.walk(g, base, out, flags, stack)
            return
        out.append(Key(base, t, default, owner.file, m.line, flags))


def legacy_aliases(repo, core):
    """Read shared aliases and the service-loaded emulator identity from pinned source."""
    provider = repo.show("src/main/resources/META-INF/services/io.floci.core.identity.EmulatorIdentity")
    names = [line.split("#", 1)[0].strip() for line in provider.splitlines()]
    names = [name for name in names if name]
    if len(names) != 1:
        raise SystemExit("expected exactly one EmulatorIdentity provider")
    source = core.show("runtime/src/main/java/io/floci/core/config/LegacyKey.java")
    source += "\n" + repo.show("src/main/java/" + names[0].replace(".", "/") + ".java")
    pattern = r'new LegacyKey\(\s*"([^"\n]+)"\s*,\s*"([^"\n]+)"(?:\s*,\s*(?:LegacyKey\.)?Conversion\.([A-Z_]+))?\s*\)'
    return sorted(set((old, new, conversion or "NONE")
                      for old, new, conversion in re.findall(pattern, source)))


def load_emulator(root, emu, ref):
    repo_dir, pkg, env_prefix = EMULATORS[emu]
    repo = Repo(os.path.join(root, repo_dir), ref)
    files = repo.grep_files(r"@ConfigMapping", "src/main/java")
    pom = repo.show("pom.xml")
    version = re.search(r"<floci-core.version>([^<]+)</floci-core.version>", pom)
    if not version or not re.fullmatch(r"\d+\.\d+\.\d+(?:-[A-Za-z0-9.]+)?", version[1]):
        raise SystemExit(f"{emu}: expected a concrete floci-core.version in pom.xml")
    core = Repo(os.path.join(root, "floci-core"), "v" + version[1])
    core_files = core.grep_files(r"public interface", "runtime/src/main/java/io/floci/core/config")
    if not core_files:
        raise SystemExit(f"{emu}: core {core.ref} has no configuration source")
    repo.core_metadata = (version[1], core.ref, core.sha())
    repo.legacy_aliases = legacy_aliases(repo, core)
    types = []
    for f in sorted(core_files):
        types.extend(parse_file(core.show(f), f"floci-core@{core.ref}/{f}"))
    for f in sorted(files):
        types.extend(parse_file(repo.show(f), f))
    model = Model(types)
    # Pull in group interfaces defined in other files, until every referenced type resolves.
    seen_files = set(files)
    for _ in range(5):
        missing = set()
        for t in list(model.types):
            if t.kind != "interface":
                continue
            references = list(t.extends) + [m.type for m in t.methods]
            for reference in references:
                for name in re.findall(r"[A-Z][\w]*", reference):
                    if name in JAVA_LEAF_TYPES:
                        continue
                    if model.resolve(name, t) is None:
                        missing.add(name)
        if not missing:
            break
        new_files = set()
        for name in sorted(missing):
            for f in repo.grep_files(rf"(interface|enum|record|class) {name}\b", "src/main/java"):
                if f not in seen_files:
                    new_files.add(f)
        if not new_files:
            break
        for f in sorted(new_files):
            seen_files.add(f)
            model.types.extend(parse_file(repo.show(f), f))
        model = Model(model.types)
    roots = [t for t in model.types if t.config_prefix is not None]
    keys = []
    prefixes = []
    for r in roots:
        out = []
        model.walk(r, "", out)
        prefixes.append(r.config_prefix)
        keys.extend((r.config_prefix, k) for k in out)
    for t in model.types:
        for parent in t.extends:
            if model.resolve(parent, t) is None:
                raise SystemExit(f"{emu}: unresolved inherited config interface {parent} in {t.file}")
    return repo, model, prefixes, keys, env_prefix


JAVA_LEAF_TYPES = {
    "String", "Integer", "Long", "Boolean", "Double", "Float", "Short", "Byte", "Character",
    "Optional", "OptionalInt", "OptionalLong", "OptionalDouble", "List", "Set", "Map",
    "Duration", "URI", "URL", "Path", "File", "Instant", "BigDecimal", "BigInteger",
    "Pattern", "InetAddress", "Charset", "Locale", "ZoneId", "UUID", "Class", "Object",
    "LocalDate", "LocalTime", "LocalDateTime", "MemorySize",
}


# --------------------------------------------------------------------------------------------
# application.yml (the bundled values that override @WithDefault)
# --------------------------------------------------------------------------------------------

def strip_yaml_comment(s):
    out, quote = [], None
    for k, c in enumerate(s):
        if quote:
            if c == quote:
                quote = None
        elif c in "\"'" and (k == 0 or s[k - 1] in " :-[,"):
            quote = c
        elif c == "#" and (k == 0 or s[k - 1] in " \t"):
            break
        out.append(c)
    return "".join(out).rstrip()


def yaml_scalar(v):
    v = v.strip()
    if len(v) >= 2 and v[0] == v[-1] and v[0] in "\"'":
        return v[1:-1]
    if v.startswith("[") and v.endswith("]"):
        return ",".join(yaml_scalar(x) for x in v[1:-1].split(",") if x.strip())
    return v


def parse_yaml(text):
    """A small reader for the block-style YAML in application.yml: nested mappings, sequences
    of scalars and of mappings, flow lists, quoted scalars and folded/literal block scalars.
    Returns {dotted.key: (value, line)}; a sequence of scalars becomes one comma-joined value
    and a sequence of mappings uses [i] indexes. Profile sections ("%test") are skipped."""
    out = {}
    stack = []  # (indent, path, is_item)
    lines = text.split("\n")
    i = 0
    seq_index = {}
    while i < len(lines):
        raw = lines[i]
        lineno = i + 1
        i += 1
        content = strip_yaml_comment(raw)
        if not content.strip() or content.strip() in ("---", "..."):
            continue
        indent = len(content) - len(content.lstrip(" "))
        body = content.strip()
        if body.startswith("- ") or body == "-":
            while stack and (stack[-1][0] > indent or (stack[-1][0] == indent and stack[-1][2])):
                stack.pop()
            parent = stack[-1][1] if stack else ""
            item = body[1:].strip()
            m = re.match(r'^("[^"]*"|\'[^\']*\'|[^:\s][^:]*?)\s*:(\s+(.*))?$', item)
            if m:
                idx = seq_index.get(parent, 0)
                seq_index[parent] = idx + 1
                ipath = f"{parent}[{idx}]"
                stack.append((indent, ipath, True))
                key = yaml_scalar(m.group(1))
                val = (m.group(3) or "").strip()
                if val:
                    out[f"{ipath}.{key}"] = (yaml_scalar(val), lineno)
                else:
                    stack.append((indent + 2, f"{ipath}.{key}", False))
            else:
                prev = out.get(parent)
                v = yaml_scalar(item)
                out[parent] = ((prev[0] + "," + v) if prev and prev[0] else v, prev[1] if prev else lineno)
            continue
        while stack and stack[-1][0] >= indent:
            stack.pop()
        m = re.match(r'^("[^"]*"|\'[^\']*\'|[^:\s][^:]*?)\s*:(\s+(.*))?$', body)
        if not m:
            continue
        key = yaml_scalar(m.group(1))
        val = (m.group(3) or "").strip()
        parent = stack[-1][1] if stack else ""
        if parent.startswith("%") or key.startswith("%"):
            path = "%" + key
        else:
            path = f"{parent}.{key}" if parent else key
        if val in (">", ">-", "|", "|-", ">+", "|+"):
            block = []
            while i < len(lines) and (not lines[i].strip() or
                                      len(lines[i]) - len(lines[i].lstrip(" ")) > indent):
                block.append(lines[i].strip())
                i += 1
            out[path] = (" ".join(b for b in block if b), lineno)
        elif val:
            out[path] = (yaml_scalar(val), lineno)
        else:
            stack.append((indent, path, False))
    return {k: v for k, v in out.items() if not k.startswith("%")}


# --------------------------------------------------------------------------------------------
# Inventory per emulator
# --------------------------------------------------------------------------------------------

@dataclass
class Entry:
    key: str        # full property name including the prefix
    rel: str        # property name relative to the prefix
    env: str
    type: str
    default: str
    bundled: str
    source: str     # file:line
    flags: str


def key_regex(rel_with_star):
    parts = []
    for tok in re.split(r"(\*|\[\*\])", rel_with_star):
        if tok == "*":
            parts.append(r"[^.]+")
        elif tok == "[*]":
            parts.append(r"\[\d+\]")
        else:
            parts.append(re.escape(tok))
    return re.compile("^" + "".join(parts) + "$")


def inventory(root, emu, ref):
    repo, model, prefixes, keys, env_prefix = load_emulator(root, emu, ref)
    yml_path = "src/main/resources/application.yml"
    yml = parse_yaml(repo.show(yml_path))
    entries = []
    matched_yml = set()
    for prefix, k in keys:
        full = f"{prefix}.{k.name}" if k.name else prefix
        bundled = None
        if full in yml:
            bundled = f"{yml[full][0]} @ application.yml:{yml[full][1]}"
            matched_yml.add(full)
        elif "*" in full:
            rx = key_regex(full)
            hits = sorted(y for y in yml if rx.match(y))
            matched_yml.update(hits)
            if hits:
                vals = sorted({yml[h][0] for h in hits})
                bundled = f"{len(hits)} set: {', '.join(vals)}"
        entries.append(Entry(full, k.name, env_name(env_prefix, k.name), k.type,
                             k.default, bundled, f"{k.file}:{k.line}", ",".join(k.flags)))
    unknown_yml = []
    for y, (v, line) in sorted(yml.items()):
        if any(y == p or y.startswith(p + ".") for p in prefixes) and y not in matched_yml:
            unknown_yml.append((y, v, line))
    return {
        "repo": repo, "sha": repo.sha(), "prefixes": prefixes, "env_prefix": env_prefix,
        "entries": entries, "by_rel": {e.rel: e for e in entries},
        "unknown_yml": unknown_yml, "warnings": model.warnings,
        "core": repo.core_metadata, "aliases": repo.legacy_aliases,
    }


def esc(v):
    return "" if v is None else str(v).replace("\t", " ").replace("\n", " ")


def render_dump(emu, inv):
    lines = [
        f"# Every config key of floci-{emu} ({', '.join(inv['prefixes'])}), from its @ConfigMapping interfaces.",
        "# Generated by generate.py; do not edit. --check ignores the :line numbers.",
        "# Columns: key, env var, Java type, @WithDefault, bundled application.yml value, source, flags",
        "# A '*' segment is a Map key; '[*]' is a List index (env var: ..._0__FIELD).",
        "key\tenv\ttype\tdefault\tbundled\tsource\tflags",
    ]
    for e in inv["entries"]:
        lines.append("\t".join(esc(x) for x in (
            e.key, e.env, e.type, "" if e.default is None else (e.default or '""'),
            e.bundled, e.source, e.flags)))
    if inv["unknown_yml"]:
        lines.append("")
        lines.append("# application.yml keys under the prefix that match no mapping method"
                     " (legacy aliases, or keys read outside @ConfigMapping)")
        for y, v, line in inv["unknown_yml"]:
            lines.append(f"# yml-only\t{y}\t{esc(v)}\tapplication.yml:{line}")
    for w in inv["warnings"]:
        lines.append(f"# parser warning: {w}")
    return "\n".join(lines) + "\n"


# --------------------------------------------------------------------------------------------
# Canonical mapping (the input for core's legacy-key interceptor)
# --------------------------------------------------------------------------------------------

@dataclass
class K:
    """A config key, relative to the emulator prefix. A '*' segment matches one Map key or
    one named per-service group; '[*]' matches a List index."""
    rel: str


@dataclass
class H:
    """A value hard-coded in source instead of configurable: the first line matching the
    regex in the given path is cited."""
    path: str
    regex: str
    value: str


# Status tags, in the canonical cell.
DECIDED = "decided"    # a canonical name or shape chosen for core
PROPOSED = "proposed"  # proposed, not yet decided
LEGACY = "legacy alias" # an old key an emulator still reads; maps to the canonical key above it
SAME = "same key"      # the same key wherever it exists; canonical by default, no alias needed
TIER3 = "aws only"     # cloud-neutral, but moves to core only when a second emulator adopts it
STAYS = "stays per emulator" # cloud- or service-specific: not a core key
CONST = "core constant"      # not a key: a fixed value core owns

PA = "src/main/java/io/floci/aws"
PZ = "src/main/java/io/floci/az"
PG = "src/main/java/io/floci/gcp"
PO = "src/main/java/io/floci/oci"
YML = "src/main/resources/application.yml"

# These notes describe current contracts; keys and defaults come from pinned source.
NOTES = {
    "docker.network": "Shared sidecar network. services.docker-network remains a deprecated alias; per-service network overrides stay emulator-owned.",
    "docker.api-timeout": "Duration; AWS keeps api-timeout-seconds as a seconds-to-duration alias. Docker transport validation and retry budgets remain emulator-owned.",
    "docker.host-override": "Canonical override; AWS's former Lambda key and Azure's Functions key remain aliases.",
    "storage.services.*.flush-interval": "Per-service Duration overrides stay in each emulator. The former millisecond keys remain conversion aliases where declared.",
    "storage.hybrid.flush-interval": "Shared fallback Duration for stores without a per-service interval. AWS always supplies a per-service interval (5000 ms fallback), so this global value does not change AWS store timing. Azure also accepts storage.hybrid.flush-interval-ms.",
    "jackson.max-string-length": "Jackson string-length limit (not the HTTP request-body size). 100,000,000 by default; Azure overrides it to 536,870,912. Used by the Quarkus-managed mapper and configured large-payload builders, not every standalone mapper. AWS ordinary mapper builders retain 20,000,000. Changing configuration after a mapper is built does not rebuild it.",
    "tls.https-port": "Canonical public HTTPS port; AWS still accepts tls.aws-https-port.",
    "init-hooks.dir": "An unset directory uses the emulator identity's default root; only AWS also searches the LocalStack compatibility root.",
}


def sections(invs):
    """Inventory all current core-group keys, collapsing fixed per-service groups to patterns."""
    groups = {}
    for inv in invs.values():
        for entry in inv["entries"]:
            if not is_core_relevant(entry.rel):
                continue
            key = re.sub(r"^storage\.services\.[^.]+\.(mode|flush-interval)$",
                         r"storage.services.*.\1", entry.rel)
            group = key.split(".", 1)[0] if "." in key else "Base and edge"
            groups.setdefault(group, set()).add(key)
    for title in sorted(groups, key=lambda name: (name != "Base and edge", name)):
        rows = []
        for key in sorted(groups[title]):
            srcs = {emu: K(key) for emu, inv in invs.items() if resolve_k(inv, K(key))}
            rows.append((key, "current key", srcs, NOTES.get(key, "")))
        yield title, rows


def render_aliases(invs):
    out = ["# Accepted legacy configuration keys", "",
           "Generated from the pinned core shared aliases and each emulator's identity provider.", "",
           "Names are relative to the property prefix. Canonical settings win at equal source priority; a higher-priority legacy setting can override a lower-priority bundled/default value. Expressions are expanded before numeric unit conversion. Environment spelling follows SmallRye conventions; wildcard map segments need a matching property name in another source when ambiguous.", "",
           "| Emulator | Legacy key | Legacy environment | Canonical key | Canonical environment | Conversion |",
           "|---|---|---|---|---|---|"]
    for emu, inv in invs.items():
        for old, new, conversion in inv["aliases"]:
            out.append("| " + " | ".join([emu, f"`{old}`", f"`{env_name(inv['env_prefix'], old)}`",
                                         f"`{new}`", f"`{env_name(inv['env_prefix'], new)}`", conversion]) + " |")
    return "\n".join(out) + "\n"


CORE_ROOTS = {"port", "hostname", "base-url", "max-request-size", "protocols.max-request-size",
              "services.docker-network", "services.lambda.docker-host-override",
              "services.functions.docker-host-override"}
CORE_GROUP_PREFIXES = ("docker.", "storage.", "dns.", "tls.", "init-hooks.", "jackson.",
                       "security.", "request-log.")


def is_core_relevant(rel):
    return rel in CORE_ROOTS or rel.startswith(CORE_GROUP_PREFIXES)


def cell_escape(s):
    return s.replace("|", "\\|")


def short_src(path_line):
    path, line = path_line.rsplit(":", 1)
    return f"{path.rsplit('/', 1)[-1]}:{line}"


def resolve_k(inv, k):
    """Returns the entries a K matches."""
    if "*" not in k.rel:
        e = inv["by_rel"].get(k.rel)
        return [e] if e else []
    rx = key_regex(k.rel)
    return [e for e in inv["entries"] if rx.match(e.rel) or e.rel == k.rel]


def fmt_default(e):
    d = "none" if e.default is None else f"`{e.default}`" if e.default else '`""`'
    if e.bundled and "@" in e.bundled:
        val = e.bundled.split(" @ ")[0]
        if val != (e.default or ""):
            d += f" (yml `{val}`)"
    return d


def effective(e):
    """The bundled application.yml value when set, else the @WithDefault."""
    v = e.bundled.split(" @ ")[0] if e.bundled and " @ " in e.bundled else e.default
    if v is None:
        return None
    m = re.fullmatch(r"\$\{[A-Z][A-Z0-9_]*:(.*)\}", v)
    if m:  # ${SOME_ENV:fallback} evaluates to the fallback when the env var is unset
        v = m.group(1)
    return v or None  # SmallRye treats an empty value as unset


ENV_REF = re.compile(r"\$\{([A-Z][A-Z0-9_]*)")


def env_aliases(inv, src):
    """Environment variables an application.yml expression reads for this key, other than the
    standard <PREFIX>_<KEY> form (which SmallRye's env source handles anyway)."""
    if not isinstance(src, K):
        return []
    out = []
    for e in resolve_k(inv, src):
        for name in ENV_REF.findall(e.bundled or ""):
            if name != e.env and name not in out:
                out.append(name)
    return out


def render_cell(inv, src, used):
    if src is None:
        return "", None, None
    if isinstance(src, H):
        hits = inv["repo"].grep_lines(src.regex, src.path)
        if not hits:
            return f"NOT FOUND: hard-coded `{src.regex}` in `{src.path}`", None, None
        path, no, _ = hits[0]
        return f"hard-coded: {src.value} ({short_src(f'{path}:{no}')})", None, None
    es = resolve_k(inv, src)
    if not es:
        return f"MISSING `{src.rel}`", None, None
    used.update(e.rel for e in es)
    if len(es) == 1 and "*" not in src.rel:
        e = es[0]
        return f"`{e.rel}` = {fmt_default(e)}", e.type, effective(e)
    defaults = sorted({"none" if e.default is None else e.default for e in es})
    types = sorted({e.type for e in es})
    names = sorted({e.rel for e in es})
    if len(names) == 1:
        label = f"`{names[0]}`"
    else:
        label = f"`{src.rel}` ({len(names)} keys)"
    shown = ", ".join("none" if d == "none" else f"`{d}`" for d in defaults)
    return f"{label} = {shown}", "/".join(types), ",".join(sorted({effective(e) or "" for e in es}))


def render_mapping(invs):
    out = []
    used = {e: set() for e in EMU_ORDER}
    counts = {}
    for title, rows in sections(invs):
        out.append(f"### {title}\n")
        out.append("| Current configuration key | aws (`floci.`) | az (`floci-az.`) | gcp (`floci-gcp.`) | oci (`floci-oci.`) | Notes |")
        out.append("|---|---|---|---|---|---|")
        for canonical, status, srcs, note in rows:
            counts[status] = counts.get(status, 0) + 1
            cells, types, defaults = [], {}, {}
            for emu in EMU_ORDER:
                c, t, d = render_cell(invs[emu], srcs.get(emu), used[emu])
                cells.append(cell_escape(c))
                if t is not None:
                    types[emu] = t
                    defaults[emu] = d
            notes = []
            if len(set(types.values())) > 1:
                notes.append("Type differs: " + ", ".join(f"{e} `{t}`" for e, t in types.items()) + ".")
            if len(set(defaults.values())) > 1 and "default" not in note.lower():
                notes.append("Defaults differ.")
            for emu in EMU_ORDER:
                extra = env_aliases(invs[emu], srcs.get(emu))
                if extra:
                    notes.append(f"{emu} also reads env " + ", ".join(f"`{x}`" for x in extra)
                                 + " through `application.yml`.")
            if note:
                notes.append(note)
            canon = f"`{canonical}`" if not canonical.startswith("(") else canonical
            out.append(f"| {cell_escape(canon)}<br>*{status}* | " + " | ".join(cells)
                       + f" | {cell_escape(' '.join(notes))} |")
        out.append("")
    # every core-relevant key must be claimed by a row
    out.append("### Core-group keys not in the table\n")
    missing = []
    for emu in EMU_ORDER:
        for e in invs[emu]["entries"]:
            if is_core_relevant(e.rel) and e.rel not in used[emu]:
                missing.append(f"- {emu}: `{e.rel}` ({short_src(e.source)})")
    out.extend(missing or ["None. Every key in the core groups of the four dumps is mapped above."])
    out.append("")
    summary = ", ".join(f"{n} {s}" for s, n in sorted(counts.items(), key=lambda x: -x[1]))
    return "\n".join(out), summary


def render_core_relevant(invs):
    out = ["# Core-relevant config keys per emulator",
           "",
           "Generated by `generate.py`; do not edit. Keys in the shared and emulator-owned configuration groups (docker, storage, "
           "dns, tls, init-hooks, jackson, the edge settings `port`, `hostname`, `base-url`, the request size "
           "limit, CORS and request log, the shared Docker network and the Docker host override), as declared "
           "at the pinned emulator refs, including inherited groups from each declared core version. The full inventory is in `dumps/`.", ""]
    for emu in EMU_ORDER:
        inv = invs[emu]
        rows = [e for e in inv["entries"] if is_core_relevant(e.rel)]
        out.append(f"## floci-{emu} (prefix `{inv['prefixes'][0]}`, env `{inv['env_prefix']}`), {len(rows)} keys\n")
        out.append("| Key | Env var | Type | Default | Bundled (`application.yml`) | Source |")
        out.append("|---|---|---|---|---|---|")
        for e in rows:
            d = "" if e.default is None else f"`{e.default}`" if e.default else '`""`'
            b = e.bundled.split(" @ ")[0] if e.bundled else ""
            out.append("| " + " | ".join(cell_escape(x) for x in (
                f"`{e.rel}`", f"`{e.env}`", f"`{e.type}`", d, f"`{b}`" if b else "",
                short_src(e.source))) + " |")
        out.append("")
    return "\n".join(out)


# --------------------------------------------------------------------------------------------
# Output and check
# --------------------------------------------------------------------------------------------

BEGIN = "<!-- BEGIN GENERATED: python3 -I generate.py -->"
END = "<!-- END GENERATED -->"


def build(root, ref):
    invs = {emu: inventory(root, emu, ref) for emu in EMU_ORDER}
    files = {}
    for emu in EMU_ORDER:
        files[f"dumps/{emu}.tsv"] = render_dump(emu, invs[emu])
    files["core-relevant.md"] = render_core_relevant(invs) + "\n"
    files["legacy-keys.md"] = render_aliases(invs)
    mapping, summary = render_mapping(invs)
    counts = ", ".join(f"{emu} {len(invs[emu]['entries'])}" for emu in EMU_ORDER)
    gen = (f"{BEGIN}\n\nKeys per emulator on `{ref}`: {counts}. Rows: {summary}.\n\n{mapping}\n{END}")
    md_path = os.path.join(HERE, "config-keys.md")
    current = open(md_path).read() if os.path.exists(md_path) else f"# Config key mapping\n\n{BEGIN}\n{END}\n"
    if BEGIN in current and END in current:
        head, rest = current.split(BEGIN, 1)
        tail = rest.split(END, 1)[1]
        files["config-keys.md"] = head + gen + tail
    else:
        files["config-keys.md"] = current.rstrip("\n") + "\n\n" + gen + "\n"
    refs = "".join(f"floci-{emu}\t{ref}\t{invs[emu]['sha']}\n" for emu in EMU_ORDER)
    refs += "".join(f"floci-core/{emu}\t{invs[emu]['core'][1]}\t{invs[emu]['core'][2]}\n"
                    for emu in EMU_ORDER)
    return files, refs


LINE_NO = re.compile(r"(\.(?:java|yml)):\d+")


def normalize(text):
    return LINE_NO.sub(r"\1:N", text)


def default_root():
    """The directory holding the emulator repos: next to this checkout, or next to the main checkout when this
    is a git worktree placed elsewhere. Falls back to the first candidate when none holds floci-aws."""
    candidates = []
    for args, levels in ((["--show-toplevel"], 1), (["--path-format=absolute", "--git-common-dir"], 2)):
        try:
            path = subprocess.run(["git", "rev-parse", *args], cwd=HERE, capture_output=True, text=True,
                                  check=True).stdout.strip()
        except (OSError, subprocess.CalledProcessError):
            continue
        for _ in range(levels):
            path = os.path.dirname(path)
        candidates.append(path)
    candidates.append(os.path.abspath(os.path.join(HERE, "..", "..", "..")))
    for path in candidates:
        if os.path.isdir(os.path.join(path, "floci-aws")):
            return path
    return candidates[0]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--root", default=os.environ.get("FLOCI_ROOT") or default_root())
    ap.add_argument("--ref", default="origin/main")
    ap.add_argument("--fetch", action="store_true", help="git fetch -q origin in each repo first")
    ap.add_argument("--check", action="store_true", help="diff fresh output against the files on disk")
    ap.add_argument("--strict", action="store_true", help="with --check, also compare line numbers")
    args = ap.parse_args()
    if args.fetch:
        Repo(os.path.join(args.root, "floci-core"), "HEAD").git("fetch", "-q", "--tags", "origin")
        for emu in EMU_ORDER:
            Repo(os.path.join(args.root, EMULATORS[emu][0]), args.ref).git("fetch", "-q", "origin")
    files, refs = build(args.root, args.ref)
    if args.check:
        drift = False
        for rel, text in files.items():
            path = os.path.join(HERE, rel)
            old = open(path).read() if os.path.exists(path) else ""
            a, b = (old, text) if args.strict else (normalize(old), normalize(text))
            if a != b:
                drift = True
                sys.stdout.writelines(difflib.unified_diff(
                    a.splitlines(True), b.splitlines(True), f"{rel} (on disk)", f"{rel} (fresh)"))
        old_refs = open(os.path.join(HERE, "dumps/refs.tsv")).read() if os.path.exists(
            os.path.join(HERE, "dumps/refs.tsv")) else ""
        if old_refs != refs:
            print("note: the repos moved since the dumps were written (dumps/refs.tsv); not drift by itself.")
        if drift:
            print("drift: regenerate with `python3 -I generate.py` and review the diff.", file=sys.stderr)
            return 1
        print("ok: no drift.")
        return 0
    os.makedirs(os.path.join(HERE, "dumps"), exist_ok=True)
    for rel, text in files.items():
        with open(os.path.join(HERE, rel), "w") as f:
            f.write(text)
    with open(os.path.join(HERE, "dumps/refs.tsv"), "w") as f:
        f.write(refs)
    for line in refs.splitlines():
        print(line)
    return 0


if __name__ == "__main__":
    sys.exit(main())
