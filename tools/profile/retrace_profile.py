"""Turn ART profiles dumped off devices (cmd package dump-profiles --dump-classes-and-methods) from a minified release
build back into source names with that build's R8 mapping.txt, and merge them into the app's Baseline Profile.

    python retrace_profile.py <mapping.txt> <baseline-prof.txt> <dump.txt>...

Rules R8 inlined away or that no longer map are dropped; the existing profile's rules for classes that no longer exist
in the build (as the mapping lists them) are dropped too, so the profile follows the code.
"""
import json, re, sys
from collections import defaultdict

PRIM = {'void': 'V', 'boolean': 'Z', 'byte': 'B', 'char': 'C', 'short': 'S', 'int': 'I', 'long': 'J', 'float': 'F', 'double': 'D'}


def read_mapping(path):
    obf_to_orig = {}        # a.b -> com.x.Y
    orig_to_obf = {}
    methods = defaultdict(list)  # (obf class, obf name) -> [(orig name, ret, args, residual sig, range)]
    cls = None
    last = None
    with open(path, encoding='utf-8') as f:
        for line in f:
            if line.startswith('#'):
                continue
            if not line.startswith(' '):
                m = re.match(r'(\S+) -> (\S+):', line)
                if m:
                    cls = m.group(2)
                    obf_to_orig[cls] = m.group(1)
                    orig_to_obf[m.group(1)] = cls
                last = None
                continue
            s = line.strip()
            if s.startswith('#'):
                if last is not None and 'residualsignature' in s:
                    try:
                        last[3] = json.loads(s[1:].strip())['signature']
                    except ValueError:
                        pass
                continue
            m = re.match(r'(?:(\d+):(\d+):)?(\S+) ([^\s(]+)\(([^)]*)\)(?::\S+)? -> (\S+)$', s)
            if not m:
                last = None
                continue
            rng = (m.group(1), m.group(2))
            entry = [m.group(4), m.group(3), m.group(5), None, rng]
            methods[(cls, m.group(6))].append(entry)
            last = entry
    return obf_to_orig, orig_to_obf, methods


def jtype(t, cmap=None):
    dims = t.count('[]')
    base = t.replace('[]', '')
    if base in PRIM:
        d = PRIM[base]
    else:
        if cmap is not None:
            base = cmap.get(base, base)
        d = 'L' + base.replace('.', '/') + ';'
    return '[' * dims + d


def desc(ret, args, cmap=None):
    a = [x for x in args.split(',') if x] if args else []
    return '(' + ''.join(jtype(x, cmap) for x in a) + ')' + jtype(ret, cmap)


def parse_desc_types(d):
    """Split a JVM descriptor into its type tokens."""
    out, i = [], 0
    while i < len(d):
        j = i
        while d[j] == '[':
            j += 1
        if d[j] == 'L':
            j = d.index(';', j)
        out.append(d[i:j + 1])
        i = j + 1
    return out


def retrace_type(t, o2o):
    dims = len(t) - len(t.lstrip('['))
    base = t[dims:]
    if base.startswith('L'):
        name = base[1:-1].replace('/', '.')
        name = o2o.get(name, name)
        base = 'L' + name.replace('.', '/') + ';'
    return '[' * dims + base


def retrace_desc(d, o2o):
    args, ret = d[1:].split(')')
    return '(' + ''.join(retrace_type(t, o2o) for t in parse_desc_types(args)) + ')' + retrace_type(ret, o2o)


def main():
    mapping, baseline, dumps = sys.argv[1], sys.argv[2], sys.argv[3:]
    o2o, orig2obf, methods = read_mapping(mapping)
    rules = {}  # rule body -> flags

    def add(flags, body):
        rules[body] = ''.join(sorted(set(rules.get(body, '') + flags), key='HSP'.index))

    stats = defaultdict(int)
    for path in dumps:
        for line in open(path, encoding='utf-8'):
            line = line.strip()
            m = re.match(r'([HSP]*)(L[^;]+;)(?:->(.+))?$', line)
            if not m:
                continue
            flags, ocls, member = m.groups()
            oname = ocls[1:-1].replace('/', '.')
            cname = o2o.get(oname, oname)
            ccls = 'L' + cname.replace('.', '/') + ';'
            if member is None:
                add(flags, ccls)
                stats['classes'] += 1
                continue
            mm = re.match(r'([^(]+)(\(.*)$', member)
            mname, mdesc = mm.groups()
            cands = methods.get((oname, mname))
            if not cands:
                if oname not in o2o or mname in ('<init>', '<clinit>'):
                    # A class R8 kept by its name (a library, a keep rule): names unchanged, types retraced.
                    add(flags, f'{ccls}->{mname}{retrace_desc(mdesc, o2o)}')
                    stats['kept'] += 1
                else:
                    stats['dropped'] += 1
                continue
            # The method itself, not a frame inlined into it: of the entries sharing a line range, the last.
            outer = []
            for i, c in enumerate(cands):
                nxt = cands[i + 1] if i + 1 < len(cands) else None
                if nxt is None or c[4] == (None, None) or nxt[4] != c[4]:
                    outer.append(c)
            hit = None
            for c in outer:
                sig = c[3] or desc(c[1], c[2], orig2obf)
                if sig == mdesc:
                    hit = c
                    break
            if hit is None:
                stats['dropped'] += 1
                continue
            owner, name = ccls, hit[0]
            if '.' in name:
                # Moved here from another class (R8 merged the classes): the rule belongs to that class.
                qualifier, name = name.rsplit('.', 1)
                if '.' not in qualifier:
                    stats['dropped'] += 1
                    continue
                owner = 'L' + qualifier.replace('.', '/') + ';'
                stats['moved'] += 1
            add(flags, f'{owner}->{name}{desc(hit[1], hit[2])}')
            stats['methods'] += 1

    # The existing profile, minus classes the build no longer has (the app's own code only).
    known = set(orig2obf)
    kept_old = 0
    for line in open(baseline, encoding='utf-8'):
        line = line.strip()
        m = re.match(r'([HSP]*)(L[^;]+;)(.*)$', line)
        if not m:
            continue
        full = m.group(2)[1:-1].replace('/', '.')
        if full.startswith('com.edde746.') and full not in known and full.split('$')[0] not in known:
            stats['old dropped'] += 1
            continue
        add(m.group(1), m.group(2) + m.group(3))
        kept_old += 1
    stats['old kept'] = kept_old
    with open(baseline, 'w', encoding='utf-8', newline='\n') as f:
        for body in sorted(rules):
            f.write(rules[body] + body + '\n')
    print(dict(stats), 'rules', len(rules))


main()
