#!/usr/bin/env python3
"""Run the email search reference backend locally, using its canonical schema."""
from __future__ import annotations

import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import sqlite3
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / 'src'))
from osnativeworld.email_search import EmailSearchStore, SearchError, execute_search


def fixture_messages():
    return [
        dict(message_id='budget-original', thread_id='budget', folder='inbox',
             sender='finance@example.test', recipients=['demo@example.test'],
             subject='项目预算报告', body='请核对本周预算。附件为初稿 PDF。',
             attachments=[dict(filename='项目预算报告.pdf', mime_type='application/pdf')],
             received_at_ms=1000),
        dict(message_id='meeting', thread_id='meeting', folder='inbox',
             sender='alice@example.test', recipients=['demo@example.test'],
             subject='会议安排', body='周五十点开会，请准备进度说明。', attachments=[], received_at_ms=2000),
    ]


def error_payload(exc):
    return dict(error=dict(code=getattr(exc, 'code', 'INVALID_ARGUMENT'), message=str(exc)))


def serve(store, mailbox_id, host, port):
    class Handler(BaseHTTPRequestHandler):
        def reply(self, status, payload):
            body = json.dumps(payload, ensure_ascii=False).encode('utf-8')
            self.send_response(status)
            self.send_header('Content-Type', 'application/json; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def do_POST(self):
            if self.path != '/search':
                self.reply(404, dict(error=dict(code='NOT_FOUND', message='Use POST /search')))
                return
            try:
                length = int(self.headers.get('Content-Length', '0'))
                if not 0 < length <= 65536:
                    raise ValueError('Expected a JSON body of 1..65536 bytes')
                self.connection.settimeout(10)
                request = json.loads(self.rfile.read(length))
                result = execute_search(store, mailbox_id, request)
            except SearchError as exc:
                status = 409 if exc.code == 'CURSOR_STALE' else 400 if exc.code == 'INVALID_ARGUMENT' else 500
                if status == 500:
                    self.log_error('search service failure: %s', exc)
                self.reply(status, error_payload(exc))
                return
            except (ValueError, UnicodeError) as exc:
                self.reply(400, error_payload(exc))
                return
            except (OSError, sqlite3.Error) as exc:
                self.log_error('search storage/request I/O failure: %s', exc)
                self.reply(500, dict(error=dict(code='SERVICE_UNAVAILABLE', message='Search service could not complete the request')))
                return
            self.reply(200, result)

        def do_GET(self):
            self.reply(200 if self.path == '/health' else 404,
                       dict(status='ready', scope='local_email_search_demo') if self.path == '/health'
                       else dict(error=dict(code='NOT_FOUND', message='Use POST /search')))

    # The selected mailbox is server context, never a tool/body parameter.
    # This is a local reference adapter; production auth resolves that context.
    server = ThreadingHTTPServer((host, port), Handler)
    print(json.dumps(dict(url=f'http://{host}:{server.server_port}/search', mailbox=mailbox_id), ensure_ascii=False), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--db', required=True, type=Path, help='SQLite database belonging to this demo/worker')
    parser.add_argument('--mailbox', default='demo', help='Mailbox context selected by the caller/server')
    sub = parser.add_subparsers(dest='command', required=True)
    sub.add_parser('seed', help='Upsert two example messages; retain other records')
    put = sub.add_parser('put', help='Upsert a message from a local JSON file (environment-side demo operation)')
    put.add_argument('--file', required=True, type=Path)
    search = sub.add_parser('search', help='Execute the same handler used by HTTP')
    search.add_argument('--request', required=True, help='A JSON query object')
    http = sub.add_parser('serve', help='Expose read-only POST /search for a local UI/client')
    http.add_argument('--port', type=int, default=8765)
    args = parser.parse_args()
    try:
        store = EmailSearchStore(args.db)
        if args.command == 'seed':
            for message in fixture_messages():
                store.upsert_message(args.mailbox, message)
            result = dict(seeded=len(fixture_messages()))
        elif args.command == 'put':
            store.upsert_message(args.mailbox, json.loads(args.file.read_text(encoding='utf-8')))
            result = dict(stored=True)
        elif args.command == 'search':
            result = execute_search(store, args.mailbox, json.loads(args.request))
        else:
            serve(store, args.mailbox, '127.0.0.1', args.port)
            return 0
        print(json.dumps(result, ensure_ascii=False, indent=2))
        return 0
    except (SearchError, ValueError, OSError) as exc:
        print(json.dumps(error_payload(exc), ensure_ascii=False))
        return 1
    except sqlite3.Error as exc:
        print(json.dumps(dict(error=dict(code='STORAGE_ERROR', message=str(exc))), ensure_ascii=False))
        return 1


if __name__ == '__main__':
    raise SystemExit(main())
