"""The card the Feed device checks publish: an NSH project with one choice and one button."""
from pathlib import Path
import time
import uuid

ASSISTANT = 'org.agentos.assistant.open-access'
SOURCE = Path(__file__).resolve().parents[5] / 'system/nsh-genui/examples/feed-acceptance/App.tsx'
PARAMS = {'title': 'Feed acceptance', 'choice': 'first', 'confirm': 'Confirm feed choice',
          'options': [{'id': 'first', 'label': 'First'}, {'id': 'second', 'label': 'Second'}]}


def compile_project(call, card_id):
    """Compiles the project for one card. `call(authority, method, payload)` returns a provider's result."""
    build = call(ASSISTANT, 'genui/builds/submit', {
        'requestId': uuid.uuid4().hex, 'presentationRef': 'feed:' + card_id, 'expectedProjectRevision': 0,
        # The check publishes the envelope itself, with its own actions, rank and pin.
        'skipAutoPublish': True, 'params': PARAMS,
        'project': {'purpose': 'Feed acceptance card', 'entry': 'App.tsx',
                    'files': {'App.tsx': SOURCE.read_text(encoding='utf-8')}},
    })
    assert build['state'] == 'compiled', build
    return {key: build[key] for key in ('projectId', 'projectRevision', 'artifactKey', 'buildId')}


def feed_card(card_id, project, app, summary, rank, pin_label, intent=None):
    return {
        'schema': 'taku.feed-card/1', 'id': card_id, 'source': {'id': 'agent', 'app': app},
        'rank': rank, 'summary': summary,
        'pin': {'label': pin_label, 'icon': {'kind': 'pixel', 'glyph': 'chat'}},
        'ui': {'catalog': 'taku-nsh-1', 'project': {**project, 'presentationRef': 'feed:' + card_id, 'params': PARAMS}},
        'actions': {'confirm': {'label': 'Confirm', 'intent': intent or {'type': 'none'}}},
    }


def retired_card(card):
    """The same card in the retired format, which no publisher may use any more."""
    return {**card, 'ui': {'catalog': 'taku-feed-1', 'state': {}, 'spec': {'root': 'text', 'elements': {
        'text': {'type': 'Text', 'props': {'text': card['summary']}, 'children': []}}}}}


def wait_drawn(call, card_id, timeout=30):
    """The view of a card on Home, once its project has drawn a frame and reported its state."""
    deadline = time.monotonic() + timeout
    while True:
        view = call(ASSISTANT, 'genui/views/get', {'presentationRef': 'feed:' + card_id})
        assert view['mountOutcome'] != 'failed', view
        if view['mountOutcome'] == 'mounted' and view['firstFrameMs'] >= 0 and view['stateRevision'] > 0:
            return view
        assert time.monotonic() < deadline, view
        time.sleep(0.4)
