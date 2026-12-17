"""End-to-end phone HTTP contract, in a separate simulation-only process."""
import time
import unittest
from go2_phone_case import PhoneCase


class FollowHttpTests(PhoneCase):

    def test_offline_plan_opens_page_but_cannot_queue_motion(self):
        code,lease=self.req('/api/assistant/start',{})
        self.assertEqual(code,200)
        code,_=self.req('/api/assistant/plan',{'id':lease['id'],'token':lease['token'],
                       'plan':{'actions':['follow_start'],'message':'准备跟随'}})
        self.assertEqual(code,200)
        for _ in range(20):
            _,state=self.req('/api/assistant/state')
            if state['job']['status']=='completed':break
            time.sleep(.05)
        self.assertEqual(state['job']['results'][0]['result']['page'],'follow_auto')
        request={'requestId':state['follow']['requestId']}
        self.assertEqual(self.req('/api/follow/start',request),(409,{'error':'NOT_CONNECTED'}))
        self.assertEqual(self.req('/api/follow/start',request),(409,{'error':'FOLLOW_REQUEST_EXPIRED'}))
        self.assertFalse(self.req('/api/follow/state')[1]['active'])
        self.assertFalse(self.req('/api/state')[1]['motion']['armed'])

    def test_follow_endpoints_reject_untrusted_payloads(self):
        for path,value in [('/api/follow/start',{}),('/api/follow/observe',{'token':'fake','frameKey':'x','target':None}),
                           ('/api/follow/stop',{'action':'forward'}),('/api/follow/anything',{})]:
            code,_=self.req(path,value);self.assertEqual(code,409)


if __name__=='__main__':unittest.main()
