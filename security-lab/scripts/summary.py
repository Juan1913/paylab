#!/usr/bin/env python3
"""Resumen compacto de los informes JSON de Trivy: por imagen, paquete -> versión que lo corrige."""
import json, glob, os, collections
d = os.path.join(os.path.dirname(__file__), '..', 'reports', 'trivy')
for f in sorted(glob.glob(os.path.join(d, 'image-*.json'))):
    r = json.load(open(f))
    name = os.path.basename(f)[6:-5]
    pk = collections.defaultdict(lambda: {'sev': set(), 'fix': set(), 'n': 0, 'cur': ''})
    for res in r.get('Results', []):
        for v in res.get('Vulnerabilities') or []:
            p = pk[v['PkgName']]
            p['sev'].add(v['Severity']); p['n'] += 1; p['cur'] = v.get('InstalledVersion', '')
            if v.get('FixedVersion'): p['fix'].add(v['FixedVersion'].split(',')[-1].strip())
    tot = sum(p['n'] for p in pk.values())
    print(f"\n{name}: {tot} hallazgos HIGH/CRITICAL con arreglo disponible")
    for k, p in sorted(pk.items(), key=lambda x: -x[1]['n']):
        print(f"  {k} {p['cur']} -> {', '.join(sorted(p['fix']))}  ({p['n']}, {'/'.join(sorted(p['sev']))})")
