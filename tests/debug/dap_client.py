# Talks to `scalino debug --dap` the way an editor does: builds and launches a
# program, stops at a breakpoint, reads the stack and the locals, evaluates an
# expression and lets the program finish. Prints what it saw, for run.sh to check.
#
# Usage: dap_client.py <scalino> <project dir> <source file> <line>
import json, os, queue, subprocess, sys, threading

scalino, project, source, line = sys.argv[1], sys.argv[2], sys.argv[3], int(sys.argv[4])
adapter = subprocess.Popen([scalino, 'debug', '--dap'], cwd=project,
                           stdin=subprocess.PIPE, stdout=subprocess.PIPE)
messages = queue.Queue()


def read_messages():
    out = adapter.stdout
    while True:
        length = None
        while True:
            header = out.readline()
            if not header:
                messages.put(None)
                return
            header = header.decode().strip()
            if not header:
                break
            name, value = header.split(':', 1)
            if name.strip().lower() == 'content-length':
                length = int(value)
        messages.put(json.loads(out.read(length)))


threading.Thread(target=read_messages, daemon=True).start()
seq = 0


def send(command, arguments=None):
    global seq
    seq += 1
    message = {'seq': seq, 'type': 'request', 'command': command}
    if arguments is not None:
        message['arguments'] = arguments
    body = json.dumps(message).encode()
    adapter.stdin.write(b'Content-Length: %d\r\n\r\n' % len(body) + body)
    adapter.stdin.flush()
    return seq


pending = []


def wait(matches, what):
    for m in pending:
        if matches(m):
            pending.remove(m)
            return m
    while True:
        m = messages.get(timeout=900)
        if m is None:
            sys.exit('the adapter exited while waiting for ' + what)
        if m.get('type') == 'event' and m.get('event') == 'output':
            category = m['body'].get('category', 'console')
            for text in m['body']['output'].rstrip('\n').split('\n'):
                print('%s: %s' % (category, text))
            continue
        if matches(m):
            return m
        pending.append(m)


def response(s):
    return lambda m: m.get('type') == 'response' and m.get('request_seq') == s


def event(name):
    return lambda m: m.get('type') == 'event' and m.get('event') == name


r = wait(response(send('initialize', {
    'clientID': 'dap_client', 'adapterID': 'scalino', 'linesStartAt1': True,
    'columnsStartAt1': True, 'pathFormat': 'path'})), 'initialize')
print('initialize:', r['success'])
launch = send('launch', {'sources': [source], 'cwd': project, 'args': ['from-dap']})
wait(event('initialized'), 'initialized')
r = wait(response(send('setBreakpoints', {
    'source': {'path': os.path.join(project, source)},
    'breakpoints': [{'line': line}]})), 'setBreakpoints')
print('breakpoints:', [(b.get('verified'), b.get('line')) for b in r['body']['breakpoints']])
wait(response(send('configurationDone')), 'configurationDone')
r = wait(response(launch), 'launch')
print('launch:', r['success'], r.get('message', ''))
if not r['success']:
    sys.exit(1)
stopped = wait(event('stopped'), 'stopped')
print('stopped:', stopped['body'].get('reason'))
thread = stopped['body']['threadId']
r = wait(response(send('stackTrace', {'threadId': thread, 'levels': 3})), 'stackTrace')
for f in r['body']['stackFrames']:
    print('frame: %s %s:%s' % (f['name'], (f.get('source') or {}).get('name'), f.get('line')))
frame = r['body']['stackFrames'][0]['id']
r = wait(response(send('scopes', {'frameId': frame})), 'scopes')
r = wait(response(send('variables', {
    'variablesReference': r['body']['scopes'][0]['variablesReference']})), 'variables')
for v in r['body']['variables']:
    print('variable: %s = %s' % (v['name'], v['value']))
r = wait(response(send('evaluate', {
    'expression': 'sn print p.label', 'frameId': frame, 'context': 'repl'})), 'evaluate')
print('evaluate:', r['body'].get('result', '').strip().split('\n')[-1])
send('continue', {'threadId': thread})
r = wait(event('exited'), 'exited')
print('exited:', r['body'].get('exitCode'))
send('disconnect', {'terminateDebuggee': True})
adapter.stdin.close()
adapter.wait(timeout=60)
