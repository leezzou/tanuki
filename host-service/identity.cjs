'use strict';
// SPDX-License-Identifier: GPL-3.0-or-later
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const tls = require('node:tls');
const {execFileSync} = require('node:child_process');
const {X509Certificate} = require('node:crypto');
const {check, hash, randomUUID, isUuid} = require('./protocol.cjs');
const windows = process.platform === 'win32';
// 仅给系统 ACL 和证书助手提供必要的 Windows 路径，不继承登录变量和代理凭据。
function systemEnvironment(root) {
  const env = { DOUYA_ACL_PATH: root };
  for (const name of ['SystemRoot','WINDIR','SystemDrive','USERPROFILE','APPDATA','LOCALAPPDATA',
    'ProgramFiles','ProgramData','TEMP','TMP']) {
    if (process.env[name]) env[name] = process.env[name];
  }
  env.PATH = path.join(env.SystemRoot || 'C:\\Windows', 'System32');
  return env;
}
const ps = (command, root='') => execFileSync(path.join(process.env.SystemRoot || 'C:\\Windows',
  'System32','WindowsPowerShell','v1.0','powershell.exe'),
  ['-NoProfile','-NonInteractive','-Command',"$ErrorActionPreference='Stop';" + command],
  {encoding:'utf8', windowsHide:true, timeout:30000, stdio:['ignore','pipe','pipe'],
    env:systemEnvironment(root)}).trim();

function standardUser() {
  if (windows) {
    const admin = ps('$u=[Security.Principal.WindowsIdentity]::GetCurrent();' +
      '([Security.Principal.WindowsPrincipal]::new($u)).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)');
    check(admin === 'False', 'forbidden');
  } else {
    check(process.getuid() > 0 && process.geteuid() === process.getuid(), 'forbidden');
  }
}
function storageRoot() {
  const home = windows ? process.env.LOCALAPPDATA : os.homedir();
  check(home && path.isAbsolute(home), 'unavailable');
  return path.join(home, windows ? 'DouyaHost' : '.douya-host');
}
function owned(file, dir = false) {
  const st = fs.lstatSync(file);
  check(dir ? st.isDirectory() : st.isFile() && st.size < 65536, 'forbidden');
  if (!windows) check(st.uid === process.getuid() && !(st.mode & 0o077), 'forbidden');
}
function privateDir(root) {
  check(path.isAbsolute(root));
  if (!fs.existsSync(root)) fs.mkdirSync(root, {mode:0o700});
  owned(root, true);
  // 仅收窄专属数据子目录的权限。绝不改用户项目 ACL。
  if (windows) {
    // 直接用 SID 读取所有者与访问规则，避免 PowerShell 在离线电脑上解析域账号。
    // 目录符合要求时只核验，不重复改写已有工作目录树上的继承权限。
    ps('$p=$env:DOUYA_ACL_PATH;$s=[Security.Principal.WindowsIdentity]::GetCurrent().User;' +
       '$rule=[Security.AccessControl.FileSystemAccessRule]::new($s,"FullControl","ContainerInherit,ObjectInherit","None","Allow");' +
       'function Test-PrivateDirectory {' +
       '$a=[IO.Directory]::GetAccessControl($p,[Security.AccessControl.AccessControlSections]"Owner,Access");' +
       'if($a.GetOwner([Security.Principal.SecurityIdentifier]).Value -ne $s.Value){throw "owner"};' +
       '$r=@($a.GetAccessRules($true,$true,[Security.Principal.SecurityIdentifier]));' +
       'return ($a.AreAccessRulesProtected -and $r.Count -eq 1 -and !$r[0].IsInherited -and ' +
       '$r[0].IdentityReference.Value -eq $s.Value -and $r[0].AccessControlType -eq $rule.AccessControlType -and ' +
       '$r[0].FileSystemRights -eq $rule.FileSystemRights -and $r[0].InheritanceFlags -eq $rule.InheritanceFlags -and ' +
       '$r[0].PropagationFlags -eq $rule.PropagationFlags)};' +
       'if(!(Test-PrivateDirectory)){' +
       '$acl=[Security.AccessControl.DirectorySecurity]::new();$acl.SetAccessRuleProtection($true,$false);' +
       '$acl.AddAccessRule($rule);[IO.Directory]::SetAccessControl($p,$acl);' +
       'if(!(Test-PrivateDirectory)){throw "acl"}}',root);
  }
  return fs.realpathSync(root);
}

function makeIdentity(root, target) {
  const dir = fs.mkdtempSync(path.join(root,'.new-'));
  try {
    const write = (n,b) => fs.writeFileSync(path.join(dir,n),b,{mode:0o600,flag:'wx'});
    write('id',randomUUID());
    if (windows) {
      // 由系统 CNG 在内存中生成本服务的密钥。只在专属目录落盘，不向标准输出或系统证书库写密钥。
      // 直接生成 Node.js 能加载的 PEM，避开不同 Windows 版本的 PFX 默认算法差异。
      ps('$k=[Security.Cryptography.RSACng]::new(2048);try{' +
        '$r=[Security.Cryptography.X509Certificates.CertificateRequest]::new("CN=douya-host.localhost",$k,'+
        '[Security.Cryptography.HashAlgorithmName]::SHA256,[Security.Cryptography.RSASignaturePadding]::Pkcs1);' +
        '$san=[Security.Cryptography.X509Certificates.SubjectAlternativeNameBuilder]::new();'+
        '$san.AddDnsName("douya-host.localhost");$r.CertificateExtensions.Add($san.Build());'+
        '$c=$r.CreateSelfSigned([DateTimeOffset]::UtcNow.AddMinutes(-5),[DateTimeOffset]::UtcNow.AddYears(2));' +
        'function Write-Pem($file,$label,[byte[]]$bytes){' +
        '$p=[IO.Path]::Combine($env:DOUYA_ACL_PATH,$file);' +
        '$s=[IO.File]::Open($p,[IO.FileMode]::CreateNew,[IO.FileAccess]::Write,[IO.FileShare]::None);' +
        'try{$w=[IO.StreamWriter]::new($s,[Text.Encoding]::ASCII);' +
        '$w.WriteLine("-----BEGIN $label-----");' +
        '$w.WriteLine([Convert]::ToBase64String($bytes,[Base64FormattingOptions]::InsertLineBreaks));' +
        '$w.WriteLine("-----END $label-----");$w.Flush()}finally{$s.Dispose()}};' +
        'Write-Pem "certificate" "CERTIFICATE" $c.RawData;' +
        'Write-Pem "identity.key" "PRIVATE KEY" ($k.Key.Export([Security.Cryptography.CngKeyBlobFormat]::Pkcs8PrivateBlob))' +
        '}finally{if($c){$c.Dispose()};$k.Dispose()}',dir);
    } else {
      const openssl = ['/usr/bin/openssl','/usr/local/bin/openssl','/opt/homebrew/bin/openssl'].find(f => fs.existsSync(f));
      check(openssl, 'unsupported');
      // OpenSSL 4 拒绝带空格的服务器名称。只给新身份写入本机 DNS 名，已有设备继续按原指纹配对。
      // 用配置文件声明 SAN，兼容不支持 -addext 的系统 LibreSSL。
      write('host.cnf', [
        '[req]', 'distinguished_name=subject', 'x509_extensions=server', 'prompt=no',
        '[subject]', 'CN=douya-host.localhost', '[server]', 'subjectAltName=DNS:douya-host.localhost',
        'basicConstraints=critical,CA:FALSE',
        'extendedKeyUsage=serverAuth', 'subjectKeyIdentifier=hash', ''
      ].join('\n'));
      execFileSync(openssl, ['req','-new','-x509','-newkey','rsa:2048','-nodes','-sha256','-days','730',
        '-config','host.cnf','-keyout','identity.key','-out','certificate'],
        {cwd:dir, env:{PATH:'/usr/bin:/bin'}, timeout:30000, stdio:'ignore'});
      fs.unlinkSync(path.join(dir,'host.cnf'));
      for (const f of ['identity.key','certificate']) fs.chmodSync(path.join(dir,f),0o600);
    }
    fs.renameSync(dir,target);
  } finally {
    fs.rmSync(dir,{recursive:true,force:true});
  }
}
function identity(root) {
  const dir = path.join(root,'identity');
  if (!fs.existsSync(dir)) makeIdentity(root,dir);
  owned(dir,true);
  const read = f => {
    const p = path.join(dir,f);
    owned(p);
    return fs.readFileSync(p);
  };
  const hostId = read('id').toString();
  const cert = read('certificate');
  const x = new X509Certificate(cert);
  check(isUuid(hostId) && Date.parse(x.validFrom) <= Date.now() && Date.parse(x.validTo) > Date.now(), 'stale');
  const legacy = windows && !fs.existsSync(path.join(dir,'identity.key'));
  const options = legacy ? {pfx:read('identity.pfx'), passphrase:''} : {cert,key:read('identity.key')};
  options.minVersion = 'TLSv1.2';
  tls.createSecureContext(options);
  return {hostId, fingerprint:hash(x.raw), options};
}

function relativeInside(dir,file) {
  const rel = path.relative(dir,file);
  return rel !== '..' && !rel.startsWith('..'+path.sep) && !path.isAbsolute(rel);
}
function workspace(root, dir) {
  const cwd = fs.realpathSync(dir);
  const st = fs.statSync(cwd,{bigint:true});
  const home = fs.realpathSync(os.homedir());
  check(st.isDirectory() && !relativeInside(root,cwd) && !relativeInside(cwd,root) &&
    !relativeInside(cwd,home) && !cwd.split(path.sep).some(n => /^\.(ssh|gnupg|aws|kube|codex|claude|gemini|config|douya-host)$/i.test(n)), 'forbidden');
  return {cwd, workspaceId:hash(JSON.stringify([cwd,String(st.dev),String(st.ino)]))};
}
module.exports = {standardUser, storageRoot, privateDir, identity, workspace, relativeInside};
