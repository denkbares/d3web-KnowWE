import sys, os, re, urllib.parse
wiki, bench, out = sys.argv[1:4]
PREFIX = """PREFIX lns: <http://localhost:8095/KnowWE/Wiki.jsp?page=>
PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
PREFIX owl: <http://www.w3.org/2002/07/owl#>
PREFIX skos: <http://www.w3.org/2004/02/skos/core#>
"""
NS = dict(re.findall(r'PREFIX (\w+): <([^>]*)>', PREFIX))
files = sorted(os.path.join(wiki, f) for f in os.listdir(wiki) if f.endswith('.txt')) + [bench]
n = 0
for f in files:
    lines = open(f, encoding='utf-8').read().split('\n')
    page = urllib.parse.unquote_plus(os.path.basename(f)[:-4])
    i = 0
    while i < len(lines):
        if re.match(r'^%%sparql\b', lines[i], re.I):
            body = []
            first = re.sub(r'^%%sparql\s*', '', lines[i], flags=re.I)
            if first.strip(): body.append(first)
            i += 1
            while i < len(lines) and not lines[i].startswith('@') and lines[i].strip() not in ('%', '/%'):
                body.append(lines[i]); i += 1
            n += 1
            name = re.sub(r'[^A-Za-z0-9]+', '_', page)[:40]
            with open(os.path.join(out, f'{n:02d}-{name}.rq'), 'w', encoding='utf-8') as o:
                o.write(PREFIX + re.sub(r'<(lns|rdf|rdfs|xsd|owl|skos):', lambda m: '<' + NS[m.group(1)], '\n'.join(body)) + '\n')
        i += 1
print(n, 'queries')
