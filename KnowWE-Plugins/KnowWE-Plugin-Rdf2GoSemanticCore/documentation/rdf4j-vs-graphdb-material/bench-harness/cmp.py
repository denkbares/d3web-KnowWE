import sys
def load(d):
    r = {}
    for line in open(d + '/summary.tsv', encoding='utf-8'):
        p = line.rstrip('\n').split('\t')
        r[p[0]] = p[1:]
    return r
a, b = load(sys.argv[1]), load(sys.argv[2])
top = int(sys.argv[3]) if len(sys.argv) > 3 else 20
diff = [n for n in a if n in b and len(a[n]) == 4 and len(b[n]) == 4 and a[n][2:] != b[n][2:]]
err = [n for n in b if len(b[n]) != 4]
sa = sum(float(v[0].replace(',', '.')) for v in a.values() if len(v) == 4)
sb = sum(float(v[0].replace(',', '.')) for v in b.values() if len(v) == 4)
print(f'sum of medians: {sa:.0f} ms -> {sb:.0f} ms; results differ: {diff}; errors: {[(n, b[n][0][:120]) for n in err]}')
rows = []
for n in a:
    if n in b and len(a[n]) == 4 and len(b[n]) == 4:
        x, y = float(a[n][0].replace(',', '.')), float(b[n][0].replace(',', '.'))
        rows.append((y - x, n, x, y))
rows.sort()
print('--- most improved'); [print(f'  {x:8.1f} -> {y:8.1f} ms  {n}') for d, n, x, y in rows[:top]]
print('--- most degraded'); [print(f'  {x:8.1f} -> {y:8.1f} ms  {n}') for d, n, x, y in rows[::-1][:8] if d > 0.5]
