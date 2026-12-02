"""Offline OCR character-error measurements against supplied local reference annotations.

This command does not connect to the project database or any external model. Reports
contain hashes and metrics, not recognized document bodies or reference text.
"""
import argparse
import hashlib
import importlib.metadata
import json
from pathlib import Path
import sys
import unicodedata


def normalize(text):
    return ''.join(char for char in unicodedata.normalize('NFKC', text) if not char.isspace())


def edit_distance(reference, actual):
    previous = list(range(len(actual) + 1))
    for index, expected in enumerate(reference, 1):
        current = [index]
        for column, value in enumerate(actual, 1):
            current.append(min(current[-1] + 1, previous[column] + 1,
                               previous[column - 1] + (expected != value)))
        previous = current
    return previous[-1]


def measure(reference, actual):
    if not reference or len(reference) > 10000 or len(actual) > 10000:
        raise ValueError('OCR evaluation requires a nonempty reference and at most 10000 characters per sample.')
    errors = edit_distance(reference, actual)
    return {'edits': errors, 'referenceCharacters': len(reference), 'recognizedCharacters': len(actual),
            'cer': errors / len(reference)}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def evaluate(manifest):
    root = Path(__file__).resolve().parents[1]
    sys.path.insert(0, str(root / 'processor'))
    from parsing import OCR_DIRECTION_VERSION, OCR_LOW_CONFIDENCE, OCR_MIN_CONFIDENCE, parse_document
    manifest = Path(manifest).resolve()
    data = json.loads(manifest.read_text(encoding='utf-8'))
    if not 1 <= len(data['samples']) <= 100:
        raise ValueError('Expected between 1 and 100 annotated samples.')
    results = []
    for sample in data['samples']:
        source = (manifest.parent / sample['file']).resolve()
        if not source.is_relative_to(manifest.parent) or not source.is_file():
            raise ValueError('Evaluation sources must be local files inside the annotation directory.')
        result = parse_document(source, sample['format'])
        actual = '\n'.join(item['text'] for item in result['segments'])
        expected = sample['reference']
        results.append({'file': sample['file'], 'purpose': sample['purpose'], 'sourceSha256': sha(source),
                        'referenceSha256': hashlib.sha256(expected.encode('utf-8')).hexdigest(),
                        'recognizedSha256': hashlib.sha256(actual.encode('utf-8')).hexdigest(),
                        'raw': measure(expected, actual), 'normalized': measure(normalize(expected), normalize(actual)),
                        'segments': len(result['segments']), 'warnings': result['warnings']})
    package = Path(__import__('rapidocr_onnxruntime').__file__).parent
    return {'annotationDescription': data['description'], 'annotationSha256': sha(manifest),
            'engine': 'RapidOCR ONNX Runtime', 'engineVersion': importlib.metadata.version('rapidocr-onnxruntime'),
            'modelsSha256': {path.name: sha(path) for path in sorted((package / 'models').glob('*.onnx'))},
            'inferencePolicy': {'directionVersion': OCR_DIRECTION_VERSION, 'quarterTurns': [0, 90, 180, 270],
                                'perLineClassifier': False, 'minimumConfidence': OCR_MIN_CONFIDENCE,
                                'lowConfidenceWarningBelow': OCR_LOW_CONFIDENCE},
            'normalization': 'Unicode NFKC; remove whitespace only; punctuation, case and digits retained',
            'cerDefinition': 'Levenshtein edits / reference character count; may exceed 1 with insertions',
            'acceptanceThreshold': None, 'externalModelCalls': 0, 'samples': results}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description='Measure local OCR CER against provided annotations.')
    parser.add_argument('annotations', type=Path)
    parser.add_argument('--output', required=True, type=Path)
    args = parser.parse_args()
    report = evaluate(args.annotations)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print(f"Recorded OCR CER for {len(report['samples'])} annotated samples; no pass threshold assumed.")
