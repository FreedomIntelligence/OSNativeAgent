#!/usr/bin/env python3
"""Generate Email metadata, Service schemas and Skill bindings from one contract."""
from __future__ import annotations
import argparse
import copy
import json
from pathlib import Path
import xml.etree.ElementTree as ET

APP = Path(__file__).resolve().parents[1]
ROOT = APP.parents[1]
CONTRACT = APP / 'contracts/email-function-contract.json'


def resolve(value, definitions, depth=0):
    if depth > 16:
        raise ValueError('recursive contract definition')
    if isinstance(value, list):
        return [resolve(item, definitions, depth + 1) for item in value]
    if not isinstance(value, dict):
        return value
    if '$ref' in value:
        prefix = '#/definitions/'
        if not value['$ref'].startswith(prefix):
            raise ValueError('Only local schema definitions are accepted')
        base = copy.deepcopy(definitions[value['$ref'][len(prefix):]])
        base.update({k: v for k, v in value.items() if k != '$ref'})
        return resolve(base, definitions, depth + 1)
    return {key: resolve(item, definitions, depth + 1) for key, item in value.items()}


def text(parent, tag, value):
    ET.SubElement(parent, tag).text = str(value)


def xml_type(parent, schema, qualified):
    kind = schema['type']
    codes = {'boolean': 1, 'object': 3, 'number': 5, 'integer': 6, 'string': 8, 'array': 10}
    text(parent, 'id', 'unused')
    text(parent, 'isNullable', 'false')
    text(parent, 'type', codes[kind])
    if kind == 'array':
        xml_type(ET.SubElement(parent, 'itemType'), schema['items'], qualified + '.Item')
    elif kind == 'object':
        text(parent, 'objectQualifiedName', qualified)
        for name, item in schema.get('properties', {}).items():
            prop = ET.SubElement(parent, 'properties')
            xml_type(ET.SubElement(prop, 'dataTypeMetadata'), item, qualified + '.' + name)
            text(prop, 'id', 'unused')
            text(prop, 'name', name)
        for name in schema.get('required', []):
            text(parent, 'required', name)


def products():
    contract = json.loads(CONTRACT.read_text())
    functions = contract['functions']
    if len({item['name'] for item in functions}) != len(functions):
        raise ValueError('Duplicate function identity')
    root = ET.Element('appfunctions')
    tools = []
    resolved = copy.deepcopy(contract)
    resolved['functions'] = []
    for item in functions:
        item = copy.deepcopy(item)
        inp = resolve(item['inputSchema'], contract['definitions'])
        out = resolve(item['outputSchema'], contract['definitions'])
        item.update(inputSchema=inp, outputSchema=out)
        resolved['functions'].append(item)
        function = ET.SubElement(root, 'appfunction')
        text(function, 'id', item['name'])
        text(function, 'enabledByDefault', 'true')
        text(function, 'description', item['semantics'])
        text(function, 'osNativeSideEffect', str(item['effect'] != 'read').lower())
        parameters = {}
        for name, schema in inp.get('properties', {}).items():
            parameter = ET.SubElement(function, 'parameters')
            xml_type(ET.SubElement(parameter, 'dataTypeMetadata'), schema, 'email.' + item['name'] + '.' + name)
            text(parameter, 'id', 'unused')
            text(parameter, 'isRequired', str(name in inp.get('required', [])).lower())
            text(parameter, 'name', name)
            parameters[name] = {**schema, 'required': name in inp.get('required', [])}
        response = ET.SubElement(function, 'response')
        text(response, 'id', 'unused')
        xml_type(ET.SubElement(response, 'valueType'), out, 'email.' + item['name'] + '.Result')
        text(function, 'schemaCategory', 'dynamicworld.email')
        text(function, 'schemaName', item['name'])
        text(function, 'schemaVersion', 1)
        tools.append({'package': 'com.dynamicworld.email', 'function_id': item['name'],
                      'side_effect': item['effect'] != 'read', 'parameters': parameters})
    ET.indent(root, space='  ')
    metadata = ET.tostring(root, encoding='utf-8', xml_declaration=True) + b'\n'
    serial = lambda item: (json.dumps(item, ensure_ascii=False, indent=2) + '\n').encode()
    return {
        APP / 'app/src/main/assets/email_app_functions.xml': metadata,
        APP / 'app/src/main/assets/email_function_contract.json': serial(resolved),
        ROOT / 'runtime/dsh-osnative/skills/email/tool-contract.json': serial({'schema_version': 1, 'tools': tools}),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--check', action='store_true')
    args = parser.parse_args()
    for path, data in products().items():
        if args.check:
            if not path.exists() or path.read_bytes() != data:
                raise SystemExit('Generated contract drift: ' + str(path.relative_to(ROOT)))
        else:
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(data)
    print('Email contract: APK metadata, typed Service schema and 12 Skill bindings aligned.')


if __name__ == '__main__':
    main()
