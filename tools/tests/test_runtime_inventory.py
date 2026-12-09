import importlib.util,json,unittest
from pathlib import Path
spec=importlib.util.spec_from_file_location('inventory',Path(__file__).parents[1]/'collect_runtime_identities.py')
inventory=importlib.util.module_from_spec(spec);spec.loader.exec_module(inventory)

class RuntimeInventoryTest(unittest.TestCase):
    def raw(self,requests=None,**extra):
        return dict(nodeKey='linux-test',observedAt='2026-12-09T00:00:00Z',gpus=[dict(uuid='GPU-0',index=0),dict(uuid='GPU-1',index=1)],containers=[dict(key='a'*64,name='test',state='running',deviceRequests=requests or [],**extra)])
    def test_resolves_indices_and_all_without_exposing_config(self):
        raw=self.raw([dict(driver='nvidia',ids=['0','GPU-1'])],env=['SECRET=not-for-report'],command='not-for-report')
        report=inventory.normalize(raw,'test');item=report['instances'][0]
        self.assertEqual(['GPU-0','GPU-1'],item['gpuUuids']);self.assertTrue(item['gpuIdentityComplete'])
        self.assertNotIn('not-for-report',json.dumps(report));self.assertEqual('REAL',report['sourceKind'])
        self.assertEqual(['GPU-0','GPU-1'],inventory.normalize(self.raw([dict(driver='nvidia',count=-1)]))['instances'][0]['gpuUuids'])
    def test_unknown_devices_or_count_do_not_become_verified_or_free(self):
        for requests in [[dict(driver='nvidia',ids=['42'])],[dict(driver='nvidia',count=1)]]:
            self.assertFalse(inventory.normalize(self.raw(requests))['instances'][0]['gpuIdentityComplete'])
        self.assertFalse(inventory.normalize(self.raw(manualNvidiaDevices=True))['instances'][0]['gpuIdentityComplete'])
        self.assertTrue(inventory.normalize(self.raw())['instances'][0]['gpuIdentityComplete'])
    def test_nvidia_environment_is_considered_only_for_nvidia_runtime(self):
        self.assertEqual([],inventory.normalize(self.raw(nvidiaRuntime=False,visibleDevices='all'))['instances'][0]['gpuUuids'])
        self.assertEqual(['GPU-1'],inventory.normalize(self.raw(nvidiaRuntime=True,visibleDevices='1'))['instances'][0]['gpuUuids'])
    def test_invalid_or_missing_identity_fails(self):
        raw=self.raw();raw['gpus']=[]
        with self.assertRaises(ValueError):inventory.normalize(raw)
        raw=self.raw();raw['containers'][0]['key']='short'
        with self.assertRaises(ValueError):inventory.normalize(raw)
        with self.assertRaises(ValueError):inventory.post_report('http://remote.invalid','unused',{})

if __name__=='__main__':unittest.main()
