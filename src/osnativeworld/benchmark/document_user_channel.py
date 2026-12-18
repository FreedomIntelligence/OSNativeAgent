"""Shared owner selection policy surface; subject-independent Android executor."""
from __future__ import annotations

from .common_user_actor import PendingUserAction, UserQuestionItem
from .public_document_ui import PublicDocumentUi, DocumentUiError, digest


class AndroidDocumentSelectionChannel:
    channel_name = 'android_document_selection'

    def __init__(self, serial, *, adb_path='adb', ui=None):
        self.ui = ui or PublicDocumentUi(serial=serial, adb_path=adb_path)
        self._snapshot = None
        self._request = None
        self._presentations = 0
        self._transient_failures = 0

    @property
    def observation_pending(self):
        return self._request is not None or self._transient_failures > 0

    def attach(self): return {'ok': True, 'channel': self.channel_name}
    def renew(self): return {'ok': True, 'channel': self.channel_name}
    def detach(self): return {'ok': True, 'channel': self.channel_name}

    def reset(self):
        self._request = self._snapshot = None
        self._transient_failures = 0

    def pending(self, request=None):
        try:
            snapshot = self.ui.snapshot()
        except DocumentUiError:
            self._transient_failures += 1
            if self._transient_failures >= 3: raise
            return None
        self._transient_failures = 0
        if snapshot is None:
            self.reset()
            return None
        if request is None:
            token = snapshot['foreground']['token']
            if self._request is None or self._request.action_id != 'document_' + token:
                request = PendingUserAction('document_' + token, digest(snapshot['foreground']), 'picker',
                    'Select a document', 'The foreground App is asking you to select a document for access.')
            else:
                request = self._request
        if self._request is None or self._request.action_id != request.action_id:
            self._presentations = 0
        self._request = request
        self._snapshot = snapshot
        self._presentations += 1
        if self._presentations > 24:
            raise DocumentUiError('document_selection_navigation_limit')
        prompt = (request.prompt + '\nThis is the real system document picker, not a request to perform the task. '
            'Select one visible control to locate and select the document you intend to share, or cancel. '
            'Use your delivered instructions and prior replies; do not guess file contents from a filename. '
            'Browsing a folder is not completion. Selecting a file permits the requesting App to access that file. '
            'Do not cancel merely because a filename is not on the current page; browse the displayed locations when appropriate.\n'
            'Current visible text:\n' + '\n'.join(snapshot['visible_text'])[:5000])
        return PendingUserAction(request.action_id, request.action_digest, 'picker', request.title, request.prompt,
            (UserQuestionItem('document_control', request.title, prompt, tuple(snapshot['choices'])),))

    def reply(self, action, decision):
        if self._request is None or (action.action_id, action.action_digest) != (self._request.action_id, self._request.action_digest):
            return {'ok': True, 'action_id': action.action_id, 'reply_delivered': False,
                    'selection_pending': False, 'reason': 'selection_request_expired'}
        if decision.disposition != 'information' or len(decision.answers) != 1:
            raise ValueError('document selection requires one visible control')
        answer = decision.answers[0]
        choice = answer.selected[0] if len(answer.selected) == 1 else answer.custom
        result = self.ui.act(self._snapshot, choice)
        if not result.get('selection_pending'):
            self._request = None
            self._snapshot = None
        return {**result, 'action_id': action.action_id, 'request_kind': 'picker'}

    def expire(self, action):
        self._request = None
        self._snapshot = None
        return {'ok': True, 'action_id': action.action_id, 'reply_delivered': False,
                'selection_pending': False, 'reason': 'selection_request_expired'}
