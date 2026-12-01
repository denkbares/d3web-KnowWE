import sys
XS = '^^<http://www.w3.org/2001/XMLSchema#string>'
def norm(m, q):
    import re
    def cell(v):  # order inside GROUP_CONCAT is unspecified -> sort the parts
        return ' '.join(sorted(re.split(r'[ ,()="|\[\]]+', v)))
    return sorted('\t'.join(cell(c) for c in l.replace(XS, '').rstrip('\n').split('\t')) for l in open(f'out-{m}/{q}.rows'))
def load(m):
    d = {}
    try:
        for l in open(f'out-{m}/summary.tsv'):
            p = l.rstrip('\n').split('\t')
            d[p[0]] = (int(p[1].split()[0]), int(p[2].split()[0]), norm(m, p[0])) if len(p) == 4 else None
    except FileNotFoundError: pass
    return d
g, o, s = load('graphdb'), load('opt'), load('std')
tot = {'g':0,'o':0,'s':0}; diffo = diffs = 0
print(f"{'query':32} {'GraphDB':>8} {'RDF4J':>8} {'RDF4J+opt':>9}  rows  same-as-GraphDB(std/opt)")
for q in sorted(g):
    if g[q] is None: continue
    gg, oo, ss = g[q], o.get(q), s.get(q)
    tot['g'] += gg[0]; tot['o'] += oo[0] if oo else 0; tot['s'] += ss[0] if ss else 0
    so = 'yes' if oo and oo[2]==gg[2] else ('NO' if oo else '-')
    sst = 'yes' if ss and ss[2]==gg[2] else ('NO' if ss else '-')
    diffo += so=='NO'; diffs += sst=='NO'
    if len(sys.argv) > 1 or so=='NO' or sst=='NO' or max(gg[0], oo[0] if oo else 0, ss[0] if ss else 0) > 100:
        print(f"{q[:32]:32} {gg[0]:8} {ss[0] if ss else '-':>8} {oo[0] if oo else '-':>9}  {gg[1]:5} {sst}/{so}" + ("" if not oo or oo[1]==gg[1] else f"  opt rows {oo[1]}") + ("" if not ss or ss[1]==gg[1] else f"  std rows {ss[1]}"))
print(f"total ms: GraphDB {tot['g']}, RDF4J {tot['s']} ({len(s)} done), RDF4J+opt {tot['o']}; value diffs vs GraphDB: std {diffs}, opt {diffo}")
