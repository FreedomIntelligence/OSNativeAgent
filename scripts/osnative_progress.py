"""Host-only progress output and read-only observation of existing trajectories.

No Android/model requests, scheduling decisions, or evidence modifications.
Display failures never change subject execution. This is not scoring evidence.
"""
from __future__ import annotations

import argparse
from collections import deque
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import sys
import threading
import time


SECRET = re.compile(r'api[_-]?key|authorization|password|secret|credential|(^|_)token$', re.I)


def safe(value):
    if isinstance(value, dict):
        return {k: '<redacted>' if SECRET.search(k) else safe(v) for k, v in value.items()
                if k not in {'thinking', 'reasoning', 'analysis', 'signature', 'image', 'image_url', 'data_url'}}
    if isinstance(value, (list, tuple)):
        return [safe(v) for v in value if not isinstance(v, dict) or v.get('type') not in
                {'thinking', 'reasoning', 'redacted_thinking', 'image', 'image_url'}]
    if isinstance(value, str):
        value = re.sub(r'\bBearer\s+\S+', 'Bearer <redacted>', value, flags=re.I)
        value = re.sub(r'\bsk-[A-Za-z0-9_-]{12,}', '<redacted>', value)
        value = re.sub(r'(?i)((?:api[_-]?key|password|secret|token)\s*[=:]\s*)[^\s,;]+', r'\1<redacted>', value)
        return ''.join(c if c >= ' ' or c in '\n\t' else '?' for c in value)
    return value


def preview(value, limit=1000):
    value = safe(value)
    text = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False, default=str)
    text = text.replace('\n', ' ⏎ ')
    return text if len(text) <= limit else text[:limit] + ' … [终端截断，完整记录见 trajectory]'


def public_text(data):
    message = data.get('message', data)
    if not isinstance(message, dict):
        return ''
    content = message.get('content', [])
    if isinstance(content, str):
        return content
    texts = []
    for part in content if isinstance(content, list) else []:
        if not isinstance(part, dict): continue
        if part.get('type', 'text') == 'text' and isinstance(part.get('text'), str):
            texts.append(part['text'])
        elif part.get('type') == 'tool-result':
            texts.append(public_text(part))
    return '\n'.join(texts) or (message.get('text') if isinstance(message.get('text'), str) else '')


def describe_event(row):
    """Only public response/tool records, never private reasoning blocks."""
    kind = row.get('event_type')
    data = row.get('data')
    if not isinstance(data, dict):
        return None
    coords = ' '.join(f'{k}={data[k]}' for k in ('turn', 'step') if k in data)
    if kind in {'turn/start', 'step/start', 'turn/end', 'step/end', 'llm/retry', 'llm/retry-started'}:
        return f'{kind} {coords} {preview({k: data[k] for k in ("reason", "error", "attempt") if k in data})}'
    if kind in {'assistant/message', 'user/message'}:
        text = public_text(data)
        if kind == 'assistant/message':
            return f'模型响应 {coords}: {preview(text) if text else "已记录响应，无公开文本；查看工具调用"}'
        return f'任务进入 runtime {coords}: {preview(text)}'
    if kind == 'tool/call':
        args = data.get('arguments', data.get('input', data.get('args', {})))
        return f'ACT {coords} {data.get("name", "?")} call_id={data.get("callId", data.get("call_id", "?"))}: {preview(args)}'
    if kind == 'tool/result':
        message = data.get('message', {})
        source = message.get('source', {}) if isinstance(message, dict) else {}
        call_id = data.get('callId', data.get('call_id', source.get('callId', '?') if isinstance(source, dict) else '?'))
        result = public_text(data) or data.get('result', {k: data[k] for k in ('status', 'success', 'error') if k in data})
        return f'工具返回 {coords} call_id={call_id}: {preview(result)}'
    return None


class TrajectoryTail:
    def __init__(self, root, emit):
        self.root, self.emit = Path(root), emit
        self.positions = {}
        # Skip old attempts. Newly created files are read from their beginning.
        for path in self.paths():
            try:
                stat = path.stat()
                self.positions[path] = (stat.st_ino, stat.st_size)
            except OSError:
                pass

    def paths(self):
        return sorted(p for name in ('model.jsonl', 'tools.jsonl') for p in self.root.glob('*/' + name)
                      if not p.parent.name.startswith('_'))

    def recent(self, count=20):
        paths = self.paths()
        if not paths:
            self.emit('观察', '尚无 Session 轨迹；可能还在准入或初始化，不能据此判断任务已发送')
            return
        latest = max(paths, key=lambda p: p.stat().st_mtime_ns).parent
        rows = []
        for path in paths:
            if path.parent != latest:
                continue
            with path.open() as stream:
                for line in deque(stream, maxlen=count):
                    try:
                        row = json.loads(line)
                        if isinstance(row, dict): rows.append(row)
                    except ValueError:
                        pass
        self.emit('观察', f'最近 Session {latest.name}；以下是已有记录，不代表仍在运行')
        for row in sorted(rows, key=lambda r: r.get('event_seq', 0))[-count:]:
            text = describe_event(row)
            if text: self.emit('轨迹', f'[{latest.name}] {text}')

    def poll(self):
        rows = []
        for path in self.paths():
            try:
                stat = path.stat()
                inode, offset = self.positions.get(path, (stat.st_ino, 0))
                if inode != stat.st_ino or offset > stat.st_size: offset = 0
                with path.open('rb') as stream:
                    stream.seek(offset)
                    for _ in range(1000):
                        line = stream.readline()
                        if not line.endswith(b'\n'): break  # Leave an unfinished append for next poll.
                        offset = stream.tell()
                        try:
                            row = json.loads(line)
                            if isinstance(row, dict): rows.append((path.parent.name, row))
                        except ValueError:
                            pass
                self.positions[path] = (stat.st_ino, offset)
            except OSError:
                continue
        for session, row in sorted(rows, key=lambda item: (item[0], item[1].get('event_seq', 0))):
            text = describe_event(row)
            if text: self.emit('轨迹', f'[{session}] {text}')


class Progress:
    def __init__(self, path=None, *, runs_root=None, heartbeat=15, stream=None):
        self.stream = stream if stream is not None else sys.stderr
        self.file = None
        if path is not None:
            descriptor = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            self.file = os.fdopen(descriptor, 'w')
        self.lock = threading.Lock()
        self.phase = '准备运行'
        self.phase_at = time.monotonic()
        self.last_output = time.monotonic()
        self.heartbeat = heartbeat
        self.stop = threading.Event()
        self.tail = TrajectoryTail(runs_root, self.emit) if runs_root else None
        self.thread = threading.Thread(target=self._observe, daemon=True)

    def emit(self, label, text, *, phase=False):
        try:
            with self.lock:
                if phase:
                    self.phase, self.phase_at = preview(text), time.monotonic()
                row = {'at': datetime.now(timezone.utc).isoformat(), 'kind': label, 'message': preview(text, 1800)}
                self.last_output = time.monotonic()
                if self.file:
                    self.file.write(json.dumps(row, ensure_ascii=False) + '\n'); self.file.flush()
                try:
                    print(f'[{datetime.now().astimezone().strftime("%H:%M:%S")}] [{label}] {row["message"]}',
                          file=self.stream, flush=True)
                except (OSError, ValueError):
                    pass
        except (OSError, ValueError):
            pass  # Display failure must not turn a completed business action into an error.

    def _observe(self):
        while not self.stop.wait(0.5):
            try:
                if self.tail: self.tail.poll()
                if time.monotonic() - self.last_output >= self.heartbeat:
                    self.emit('等待', f'{self.phase}；该阶段已过 {int(time.monotonic() - self.phase_at)} 秒，暂无新进度（不是成功判定）')
            except Exception:
                self.emit('观察', '轨迹暂不可读；仅显示受影响，原运行继续')

    def __enter__(self):
        self.thread.start()
        return self

    def __exit__(self, *args):
        self.stop.set(); self.thread.join(timeout=2)
        try:
            if self.tail: self.tail.poll()
        except Exception:
            pass
        with self.lock:
            if self.file: self.file.close()


class ProgressClient:
    """Forward existing calls exactly once; do not add polls, retries or routes."""
    def __init__(self, client, progress):
        self.client, self.progress = client, progress
        self.cursors = {}

    def __getattr__(self, name):
        return getattr(self.client, name)

    def query(self, text, **kwargs):
        self.progress.emit('任务', '提交用户任务，等待 runtime 接收：' + preview(text), phase=True)
        response = self.client.query(text, **kwargs)
        body = response.body
        accepted = response.status_code in {200, 202} and body.get('accepted') is True
        label = 'runtime 已接收任务，等待 Agent 执行' if accepted else '尚未确认任务被接收'
        self.progress.emit('任务', f'{label}；HTTP={response.status_code} session={body.get("session_id")} '
                           f'delivery={body.get("delivery_status")} error={body.get("error")}', phase=True)
        return response

    def control(self, operation):
        self.progress.emit('Agent', f'执行控制操作 {operation}', phase=True)
        response = self.client.control(operation)
        self.progress.emit('Agent', f'{operation} 返回 HTTP={response.status_code} ok={response.body.get("ok")}')
        return response

    def session_events(self, session_id, **kwargs):
        response = self.client.session_events(session_id, **kwargs)
        # Desktop tails contain public text/arguments. For remote runtimes the
        # existing status feed at least exposes turns/tools without extra IO.
        if self.progress.tail is None:
            for row in response.body.get('events', []):
                seq = row.get('event_seq') if isinstance(row, dict) else None
                if isinstance(seq, int) and seq > self.cursors.get(session_id, -1):
                    self.progress.emit('Agent', f'[{session_id}] {preview(row)}')
                    self.cursors[session_id] = seq
        return response


def main():
    parser = argparse.ArgumentParser(description='只读查看已有 OS-native 轨迹；不发送任务、不访问设备、不调用模型')
    root = Path(__file__).resolve().parents[1]
    sys.path.insert(0, str(root / 'src'))
    from osnativeworld.benchmark.osnative_live import default_runtime_runs_root
    default = default_runtime_runs_root()
    parser.add_argument('--runs-root', type=Path, default=default)
    args = parser.parse_args()
    with Progress(runs_root=args.runs_root) as progress:
        progress.emit('目录', str(args.runs_root.resolve()), phase=True)
        progress.tail.recent()
        try:
            while not progress.stop.wait(1): pass
        except KeyboardInterrupt:
            pass  # Only stop this observer; never touch the benchmark process.
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
