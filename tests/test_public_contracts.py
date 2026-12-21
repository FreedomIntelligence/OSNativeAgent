"""Check public application metadata and the runtime's pinned tool surface."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

from jsonschema import Draft202012Validator
import pytest

ROOT = Path(__file__).resolve().parents[1]
CONTRACTS = ROOT / 'apps/contracts'
MANIFEST = ROOT / 'docs/app/evidence/paper-main-appfunctions.json'
MODULE = ROOT / 'runtime/dsh-osnative/src/paper-appfunctions.ts'


@pytest.mark.parametrize('path', sorted((CONTRACTS / 'apps').glob('*.json')), ids=lambda p: p.stem)
def test_application_contract(path):
    schema = json.loads((CONTRACTS / 'app_reality_contract.schema.json').read_bytes())
    Draft202012Validator.check_schema(schema)
    Draft202012Validator(schema).validate(json.loads(path.read_bytes()))


def test_paper_surface_matches_manifest_bytes(tmp_path):
    output = tmp_path / 'paper-appfunctions.ts'
    subprocess.run([sys.executable, str(ROOT / 'scripts/export_paper_appfunctions.py'),
                    '--runtime-module', str(output)], check=True)
    assert output.read_bytes() == MODULE.read_bytes()
    raw = MANIFEST.read_bytes()
    manifest = json.loads(raw)
    assert manifest['function_count'] == len(manifest['capability_ids']) == 118
    assert 'com.dynamicworld.ticketbooking/listTravelerProfiles' not in manifest['capability_ids']
    assert f'"manifest_sha256": "{hashlib.sha256(raw).hexdigest()}"' in output.read_text()


def test_capability_sources_are_published():
    for path in (ROOT / 'benchmark/scenarios').glob('*/tasks/*/task.json'):
        metadata = json.loads(path.read_bytes())['metadata']
        for source in metadata.get('capability_sources', []):
            assert (ROOT / source).is_file(), f'{path}: missing {source}'


def test_domain_annotations_reference_the_published_taxonomy():
    annotations = json.loads((ROOT / 'benchmark/taxonomies/v3_goal_annotations.json').read_bytes())
    taxonomy = (ROOT / annotations['taxonomy_path']).read_bytes()
    assert hashlib.sha256(taxonomy).hexdigest() == annotations['taxonomy_sha256']
    assert set(annotations['source_scenarios']) == {s['scenario_id'] for s in annotations['scenes']}
