"""Phone runtime HTTP regression in offline simulation; no robot or provider calls."""
import unittest
from go2_phone_case import PhoneCase


class HttpTests(PhoneCase):
    call = classmethod(PhoneCase.http.__func__)

    def test_no_execution_endpoint_and_invalid_input(self):
        for action,value in [('execute',{}),('start',{}),('phone-fix',{}),('calibrate',[]),('calibrate',{'source':'phone-colocated'})]:
            self.assertEqual(self.call('POST','/api/navigator/'+action,value)[0],409)
        self.assertFalse(self.call('GET','/api/navigator/state')[1]['realActuationAllowed'])
        self.assertFalse(self.call('GET','/api/state')[1]['connected'])

    def test_loopback_browser_boundary(self):
        self.assertEqual(self.call('GET','/navigator',Origin='https://evil.example')[0],403)
        self.assertEqual(self.call('GET','/api/navigator/state',Host='evil.example')[0],403)
        self.assertEqual(self.call('POST','/api/navigator/clear',{},Origin='null')[0],403)
        for path in ['/navigator','/navigator.js','/navigator.css']:
            self.assertEqual(self.call('GET',path)[0],200)

    def test_phone_fix_is_not_robot_anchor_over_http(self):
        data={'session':'bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb','sequence':1,'longitude':116.4,'latitude':39.9,'accuracy':30.,'ageMs':0,'provider':'network','mock':False}
        self.assertEqual(self.call('POST','/api/navigator/phone-fix',data)[0],200)
        v=self.call('GET','/api/navigator/state')[1]
        self.assertNotIn('position',v['phone']);self.assertTrue(v['phone']['valid']);self.assertFalse(v['robot']['valid'])
        self.assertEqual(self.call('POST','/api/navigator/phone-anchor',{'heading':90,'headingAccuracy':5,'floorZ':0,'colocated':True})[0],409)
        self.assertFalse(self.call('GET','/api/state')[1]['connected'])


if __name__=='__main__':unittest.main()
