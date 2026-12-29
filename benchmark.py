"""Two JVMs and a disposable PostgreSQL instance. Run from repository root."""
import json
import os
import secrets
from demo import Client, USERS
from scripts.pg_business import create_cluster, database, run
from postgres_demo import launch_pair, SCHEMA, check, sql, snapshot
from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from time import perf_counter, sleep
from math import ceil
from pathlib import Path
import tempfile


def wave(n, fn):
    gate = Barrier(n, timeout=15)

    def invoke(index):
        gate.wait()
        start = perf_counter()
        value = fn(index)
        return start, perf_counter(), value

    with ThreadPoolExecutor(n) as pool:
        rows = list(pool.map(invoke, range(n)))
    return rows


def report(label, rows, seconds):
    ms = sorted((end-start)*1000 for start, end, _ in rows)
    print(label, len(ms), 'seconds', round(seconds, 4), 'req/s', round(len(ms)/seconds, 2),
          'P50/P95/P99 ms', *(round(ms[ceil(len(ms)*p/100)-1], 3) for p in (50, 95, 99)))


def duration(rows):
    return max(r[1] for r in rows) - min(r[0] for r in rows)


def measure(ports, passwords):
    def clients(user):
        return [Client(ports[k % 2], user, passwords[user]) for k in range(8)]

    staff, managers = clients('alice'), clients('manager')
    payload = dict(amount='10.00', description='bus')
    for client in staff:
        client.headers['Idempotency-Key'] = 'bench-create'
    replay = wave(8, lambda k: staff[k].exchange('/expenses', payload))
    for client in staff:
        del client.headers['Idempotency-Key']
    report('create replay', replay, duration(replay))
    drafts = [json.loads(raw) for _, _, (code, raw) in replay if code == 201]
    check(len(drafts) == 8 and all(x == drafts[0] for x in drafts), 'create replay')
    check(sql(f'SELECT count(*) FROM {SCHEMA}.expense') == '1', 'duplicate expense')
    rows, seconds, checked = [], 0, 0
    for j in range(6):
        draft = drafts[0] if not j else staff[0].request('/expenses', payload, 201)
        eid = int(draft['id'])
        path = f'/expenses/{eid}/actions/'
        history = ['CREATE']
        states = ['DRAFT']
        revised = dict(amount='20.00', description='train')
        decision = dict(comment='checked')

        def race(options):
            nonlocal seconds
            def act(k):
                name, version, extra = options[k % len(options)]
                client = managers[k] if name == 'approve' else staff[k]
                return client.exchange(path+name, dict(version=version, **extra))
            batch = wave(8, act)
            rows.extend(batch)
            seconds += duration(batch)
            check(sum(r[2][0] == 200 for r in batch) == 1, 'single winner')
            k, = [k for k,r in enumerate(batch) if r[2][0] == 200]
            name, version, _ = options[k % len(options)]
            check(version == len(history)-1, 'stale write')
            for i, (_, _, (status, _)) in enumerate(batch):
                hidden = name == 'withdraw' and options[i % len(options)][0] == 'approve'
                check(i == k or status == 409 or (hidden and status == 404), 'unexpected error')
            history.append(name.upper())
            states.append(dict(submit='SUBMITTED', withdraw='DRAFT', revise='DRAFT',
                               approve='APPROVED')[name])
            return name

        race([('submit',0,{})])
        race([('withdraw',1,{})])
        race([('revise',2,revised), ('submit',0,{})])
        race([('submit',3,{}), ('revise',2,revised)])
        stale = wave(8, lambda k: managers[k].exchange(path+'approve', dict(version=1, **decision)))
        check(all(r[2][0] == 409 for r in stale), 'ABA approval')
        rows.extend(stale)
        seconds += duration(stale)
        if race([('approve',1,decision), ('withdraw',4,{}), ('approve',4,decision),
                 ('submit',3,{})]) == 'withdraw':
            race([('submit',5,{})])
            race([('approve',6,decision), ('approve',1,decision)])
        row, events = snapshot(eid)
        check((row['status'], row['version'], row['description'], float(row['amount'])) ==
              ('APPROVED', len(history)-1, 'train', 20), 'final row')
        check([(x['version'], x['operation'], x['from_status'], x['to_status'], x['actor'])
               for x in events] == [(v,op,states[v-1] if v else None,states[v],
                                     'manager' if op=='APPROVE' else 'alice')
                                    for v,op in enumerate(history)], str(events))
        checked += len(events)
    report('transitions', rows, seconds)
    from collections import Counter
    print(Counter(r[2][0] for r in rows))
    print('approved', 6, 'audit events verified', checked, 'stale writes 0')


def main():
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        port, admin = create_cluster(folder)
        passwords = {u: secrets.token_urlsafe(24) for u in USERS}
        env = dict(SPRING_DATASOURCE_USERNAME=os.environ['PGUSER'],
                   SPRING_DATASOURCE_PASSWORD=os.environ['PGPASSWORD'])
        url = f'jdbc:postgresql://127.0.0.1:{port}/expenses?currentSchema={SCHEMA}&ApplicationName={SCHEMA}'
        with database(folder, port):
            run('psql','-X','-w','-v','ON_ERROR_STOP=1',env=admin,input=
                "\\getenv generated NEW_APP_PASSWORD\nCREATE ROLE expense_test LOGIN PASSWORD :'generated';\n"
                "CREATE DATABASE expenses OWNER expense_test;\n")
            print('PostgreSQL', sql('SHOW server_version'))
            sql(f'CREATE SCHEMA {SCHEMA}')
            with launch_pair(folder, passwords, url, env) as ports:
                measure(ports, passwords)


if __name__ == '__main__':
    main()
