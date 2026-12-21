#!/usr/bin/env python3
"""Judge exported local rubrics once each, then import these files with score_saved_batch --reviews."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from osnativeworld.benchmark.rubric_judge import RubricJudge, digest, review_packet, write_json
from osnativeworld.artifact_paths import relative_reference
from judge_config import judge_policy, load_judge


def score_files(paths, output, judge, *, retry_errors=False):
    output = Path(output)
    outputs = []
    for source in paths:
        source = Path(source)
        packet = json.loads(source.read_text())
        attachments = source.with_name("attachments.json")
        images = json.loads(attachments.read_text()).get("images", []) if attachments.exists() else []
        result = review_packet(packet, judge, attachments=images, base_dir=source.parent, retry_errors=retry_errors,
                              on_result=lambda row: print(json.dumps({"id": row["id"], "verdict": row["verdict"],
                                  "status": row["judge_status"], "cached": row["judge"]["cached"]}, ensure_ascii=False), flush=True))
        # Retries publish a new review artifact; earlier source-bound reviews
        # and score summaries must keep referring to their original bytes.
        target = output / (digest(result) + "-reviews.json")
        write_json(target, result)
        outputs.append({"source": str(source.resolve()), "reviews": str(target.resolve()), **result["rubric_judge"]})
    manifest = {"outputs": outputs, "api_requests": sum(row["api_requests"] for row in outputs)}
    write_json(output / "rubric-results.json", {**manifest, 'path_base': 'manifest_directory',
        'outputs': [{**row, 'source': relative_reference(row['source'], output),
                     'reviews': relative_reference(row['reviews'], output)} for row in outputs]})
    return manifest


def check_service(output, judge):
    """Check text, tool verdicts and image transport without benchmark evidence."""
    import hashlib
    import io
    import uuid
    from PIL import Image

    output = Path(output)
    check_id = uuid.uuid4().hex
    image_dir = output / 'images'
    image_dir.mkdir(parents=True, exist_ok=True)
    buffer = io.BytesIO()
    Image.new('RGB', (64, 64), (0, 0, 255)).save(buffer, format='PNG')
    data = buffer.getvalue()
    image_id = hashlib.sha256(data).hexdigest()
    (image_dir / image_id).write_bytes(data)
    probes = [('text', 'pass', '记录中的状态为ready则pass，否则fail。', {'status': 'ready'}),
              ('image', 'fail', '图片的主色为红色则pass，否则fail。',
               {'image': {'attachmentId': 'sha256:' + image_id, 'mediaType': 'image/png',
                          'archive_path': 'images/' + image_id, 'bytes': len(data)}})]
    checks = []
    for kind, expected, rubric, evidence in probes:
        item = {'task_id': 'service_probe', 'stage': 'probe', 'id': kind,
                'rubric': rubric, 'evidence': evidence, 'evidence_sha256': digest(evidence)}
        row = judge.review(item, base_dir=output, source_identity={
            'protocol': 'judge_service_probe.v1', 'check_id': check_id})
        checks.append({'kind': kind, 'expected_verdict': expected, 'verdict': row['verdict'],
                       'judge_status': row['judge_status'], 'rationale': row['rationale'],
                       'passed': row['judge_status'] == 'complete' and row['verdict'] == expected,
                       'api_requests': row['judge']['api_requests'], 'cached': row['judge']['cached']})
    result = {'protocol': 'osnative.judge_service_check.v1', 'check_id': check_id, 'judge': judge.config.public_dict(),
              'passed': all(row['passed'] for row in checks), 'checks': checks,
              'api_requests': sum(row['api_requests'] for row in checks),
              'benchmark_tasks_rescored': 0, 'agent_runs': 0, 'device_reads': 0}
    write_json(output / 'service-check.json', result)
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pending", type=Path, action="append", help="pending-reviews.json from the scorer; repeat per scene.")
    parser.add_argument('--check-service', action='store_true',
                        help='Check text/tool verdicts and one synthetic image; no benchmark rescoring')
    parser.add_argument("--output", type=Path, required=True, help="Directory for new annotated review files and cache.")
    parser.add_argument("--env-file", type=Path, default=Path(".env"))
    parser.add_argument("--model", help="Offline judge model; also OSNATIVE_JUDGE_MODEL")
    parser.add_argument("--timeout", type=float, help="Seconds for the one request per rubric (default: 60).")
    parser.add_argument('--base-url', help='Separate judge service endpoint')
    parser.add_argument("--cache", type=Path, help="Defaults to OUTPUT/cache; unchanged valid judgments are reused.")
    parser.add_argument("--retry-errors", action="store_true", help="Allow one new request for cached judge errors; never retries a valid fail.")
    args = parser.parse_args()
    if args.check_service == bool(args.pending):
        parser.error('Choose --pending or --check-service')
    policy = judge_policy(model=args.model, timeout=args.timeout, env_file=args.env_file)
    config = load_judge(args.env_file, policy, base_url=args.base_url)
    judge = RubricJudge(config, args.cache or args.output / "cache", timeout_s=policy['timeout_s'])
    if args.check_service:
        result = check_service(args.output, judge)
        print(json.dumps(result, ensure_ascii=False))
        return 0 if result['passed'] else 1
    result = score_files(args.pending, args.output, judge, retry_errors=args.retry_errors)
    print(json.dumps(result, ensure_ascii=False))
    return 1 if any(row["judge_errors"] or row["evidence_errors"] for row in result["outputs"]) else 0


if __name__ == "__main__":
    raise SystemExit(main())
