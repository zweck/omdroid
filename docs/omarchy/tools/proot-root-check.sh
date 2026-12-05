set -eu
python3 - <<'PY'
import errno,json,os,signal,stat,tempfile,traceback
from pathlib import Path
flags=os.O_RDONLY|os.O_NONBLOCK|os.O_DIRECTORY|os.O_CLOEXEC|os.O_NOCTTY
root=os.stat('/')
results={}
def check(path,expected):
 fd=os.open(path,flags)
 try:
  actual=os.fstat(fd)
  assert (actual.st_dev,actual.st_ino)==(expected.st_dev,expected.st_ino),(path,actual,expected)
  return {'dev':actual.st_dev,'ino':actual.st_ino}
 finally:os.close(fd)
for path in ['/proc/self/root','/proc/'+str(os.getpid())+'/root']:
 assert stat.S_ISLNK(os.lstat(path).st_mode)
 assert os.readlink(path).startswith('/')
 results[path]=check(path,root)
 try:fd=os.open(path,flags|os.O_NOFOLLOW)
 except OSError as e:assert e.errno in (errno.ELOOP,errno.ENOTDIR),e
 else:os.close(fd);raise AssertionError('O_NOFOLLOW unexpectedly followed root link')
 # A trailing component must resolve through the root as well.
 results[path+'/usr']=check(path+'/usr',os.stat('/usr'))
with tempfile.TemporaryDirectory(prefix='omdroid-proc-root-') as folder:
 nested=Path(folder)/'nested';nested.mkdir();(nested/'marker').write_text('nested guest root\n')
 ready_r,ready_w=os.pipe();stop_r,stop_w=os.pipe()
 child=os.fork()
 if child==0:
  try:
   os.close(ready_r);os.close(stop_w)
   os.chroot(nested);os.chdir('/')
   assert Path('/marker').read_text()=='nested guest root\n'
   os.write(ready_w,b'ready');os.close(ready_w)
   os.read(stop_r,1)
   os._exit(0)
  except BaseException:
   traceback.print_exc()
   os._exit(1)
 os.close(ready_w);os.close(stop_r)
 try:
  assert os.read(ready_r,5)==b'ready','Child chroot failed'
  path='/proc/'+str(child)+'/root'
  results['child_chroot']=check(path,nested.stat())
  fd=os.open(path,flags)
  try:
   marker=os.open('marker',os.O_RDONLY,dir_fd=fd)
   try:assert os.read(marker,100)==b'nested guest root\n'
   finally:os.close(marker)
  finally:os.close(fd)
 finally:
  os.close(ready_r);os.close(stop_w)
  _,status=os.waitpid(child,0)
 assert status==0,status
 try:fd=os.open('/proc/'+str(child)+'/root',flags)
 except OSError as e:assert e.errno==errno.ENOENT,e
 else:os.close(fd);raise AssertionError('Dead child root still accessible')
print(json.dumps({'result':'passed','checks':results,'extra_checks':['lstat symlink','readlink retained','O_NOFOLLOW','root/usr','child chroot identity','openat relative marker','dead child ENOENT']},indent=2))
PY
