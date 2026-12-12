"""Fahimni eval runner: POST each manifest image to /analyze, score fields.
Usage: python run_eval.py --url http://localhost:8000/analyze --manifest manifest.json
Adjust form field names below if the API differs (check /docs)."""
import argparse, json, time, statistics, os
import urllib.request, urllib.error, mimetypes, os

def post_image(url, path, app_key=None):
    data = open(path,'rb').read()
    ctype = mimetypes.guess_type(path)[0] or 'image/jpeg'
    headers = {'Content-Type': ctype, 'X-Consent-To-Process': 'true', 'X-Consent-To-Save': 'false'}
    if app_key: headers['X-App-Key'] = app_key
    req = urllib.request.Request(url, data=data, headers=headers)
    t0=time.time()
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return json.load(r), time.time()-t0
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"HTTP {e.code}: {e.read().decode(errors='ignore')[:300]}")

def app_key_from_backend_env():
    for p in ('backend/.env', '.env'):
        try:
            for line in open(p, encoding='utf-8'):
                if line.strip().startswith('APP_KEY='):
                    return line.strip().split('=',1)[1].strip().strip('"').strip("'")
        except FileNotFoundError:
            pass
    return None

def norm(s): return ''.join(c for c in str(s or '') if c.isdigit() or c=='.')

def main():
    ap=argparse.ArgumentParser(); ap.add_argument('--url',default='http://localhost:8000/analyze')
    ap.add_argument('--manifest',default='manifest.json'); ap.add_argument('--app-key',default=os.environ.get('APP_KEY') or app_key_from_backend_env()); a=ap.parse_args()
    cases=json.load(open(a.manifest,encoding='utf-8')); rows=[]; lat=[]
    for c in cases:
        resp=None
        for attempt in range(4):
            try:
                resp,dt=post_image(a.url,c['file'],a.app_key); lat.append(dt); break
            except Exception as e:
                if '503' in str(e) or '429' in str(e):
                    wait=15*(attempt+1); print(c['file'],f'busy, retry in {wait}s'); time.sleep(wait); continue
                rows.append((c['file'],'ERROR',str(e))); break
        if resp is None:
            if not rows or rows[-1][0]!=c['file']: rows.append((c['file'],'ERROR','still busy after retries'))
            continue
        time.sleep(4)
        f=resp.get('fields') or {}
        checks=[]
        if 'amount' in c: checks.append(('amount', norm(f.get('amount'))==norm(c['amount'])))
        if 'deadline' in c: checks.append(('deadline', c['deadline'] in str(f.get('deadline') or '')))
        if 'issuer' in c: checks.append(('issuer', c['issuer'].lower() in str(f.get('issuer') or '').lower()))
        if 'message_contains' in c: checks.append(('answer', all(s in str(resp.get('message')) for s in c['message_contains'])))
        if 'message_excludes' in c: checks.append(('no_wrong_name', not any(s in str(resp.get('message')) for s in c['message_excludes'])))
        outcome_ok = resp.get('outcome')==c.get('expected_outcome')
        rows.append((c['file'], resp.get('outcome'), f"outcome_ok={outcome_ok} "+' '.join(f"{k}={'OK' if v else 'WRONG'}" for k,v in checks)+f" conf={resp.get('confidence')} {dt:.1f}s"))
    for r in rows: print(*r)
    if lat: print(f"\nLatency median {statistics.median(lat):.1f}s  max {max(lat):.1f}s  n={len(lat)}")
if __name__=='__main__': main()
