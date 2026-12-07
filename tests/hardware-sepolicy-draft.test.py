#!/usr/bin/env python3
"""Static checks for the hardware broker SELinux draft and the live worker boundary it relies on."""
import pathlib
import re
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]
DRAFT = ROOT / 'system/hardware/sepolicy/taku_hardware.te.draft'
WORKER = ROOT / 'image/sepolicy/taku_agent_worker.te'
RAW_HARDWARE_SERVICES = ('cameraserver_service', 'usb_service', 'bluetooth_manager_service', 'servicediscovery_service')


def rules(path):
    lines = [line.split('#', 1)[0].strip() for line in path.read_text(encoding='utf-8').splitlines()]
    return [line for line in lines if line]


class HardwareSepolicyDraftTests(unittest.TestCase):
    def test_draft_is_not_part_of_the_built_policy(self):
        self.assertFalse((ROOT / 'image/sepolicy/taku_hardware.te').exists(), 'draft must not be built before the topology decision')

    def test_live_worker_has_no_raw_hardware_access(self):
        text = WORKER.read_text(encoding='utf-8')
        for service in RAW_HARDWARE_SERVICES:
            self.assertNotRegex(text, rf'\b{service}\b', f'worker must not find {service}')
        self.assertNotRegex(text, r'\busb_device\b|\bcamera_device\b|ttyACM|/dev/bus/usb')
        self.assertIn('binder_call(taku_agent_worker, { system_server surfaceflinger servicemanager platform_app_all', text)

    def test_live_secret_and_token_guarantees_unchanged(self):
        text = WORKER.read_text(encoding='utf-8')
        self.assertIn('neverallow { taku_agent_worker taku_system_app } taku_secret_file:{ dir file lnk_file sock_file fifo_file } *;', text)
        self.assertIn('neverallow taku_agent_worker taku_system_app:unix_stream_socket connectto;', text)

    def test_draft_never_grants_worker_raw_hardware(self):
        for rule in rules(DRAFT):
            if not rule.startswith('allow taku_agent_worker'):
                continue
            for service in RAW_HARDWARE_SERVICES:
                self.assertNotIn(service, rule)
            self.assertNotRegex(rule, r'\b(usb_device|camera_device)\b')
            self.assertNotIn('taku_system_app', rule)
            self.assertNotIn('taku_secret_file', rule)

    def test_draft_extends_existing_neverallows_to_new_domain(self):
        draft = rules(DRAFT)
        self.assertIn('neverallow taku_hardware taku_secret_file:{ dir file lnk_file sock_file fifo_file } *;', draft)
        self.assertIn('neverallow taku_hardware taku_system_app:unix_stream_socket connectto;', draft)
        self.assertIn('neverallow taku_agent_worker { cameraserver_service usb_service bluetooth_manager_service }:service_manager find;', draft)

    def test_draft_data_plane_is_binder_pipes_only(self):
        joined = '\n'.join(rules(DRAFT))
        self.assertNotRegex(joined, r'(?m)^allow taku_agent_worker taku_hardware:unix_stream_socket')
        self.assertNotRegex(joined, r'(?m)^allow taku_agent_worker taku_hardware:memfd_file')
        self.assertRegex(joined, r'allow taku_agent_worker taku_hardware:fifo_file \{ read write getattr \};')

    def test_no_permissive_domain(self):
        self.assertIsNone(re.search(r'(?m)^\s*permissive\b', DRAFT.read_text(encoding='utf-8')))


if __name__ == '__main__':
    unittest.main()
