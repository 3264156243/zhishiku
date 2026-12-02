param([switch]$Acceptance)
$ErrorActionPreference='Stop'
$root=Split-Path -Parent $PSScriptRoot
$fixtureName='webhook-fixture-'+[Guid]::NewGuid().ToString('N')
$vars=@('WEBHOOK_TEST_CERT','WEBHOOK_TEST_KEY','JDK_JAVA_OPTIONS','KNOWLEDGE_WEBHOOK_ENABLED','KNOWLEDGE_WEBHOOK_DESTINATION','KNOWLEDGE_WEBHOOK_SECRET')
$previous=@{}
foreach ($name in $vars) { $previous[$name]=[Environment]::GetEnvironmentVariable($name,'Process') }
Push-Location $root
try {
    if (Get-NetTCPConnection -State Listen -LocalPort 8097 -ErrorAction SilentlyContinue) {
        throw '隔离接收器端口 8097 已占用'
    }
    $fixture=New-Item -ItemType Directory -Path (Join-Path $root ".local/$fixtureName")
    $env:WEBHOOK_TEST_CERT=Join-Path $fixture.FullName 'cert.pem'
    $env:WEBHOOK_TEST_KEY=Join-Path $fixture.FullName 'key.pem'
    @'
from datetime import datetime, timedelta, timezone
from ipaddress import ip_address
from pathlib import Path
import os
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.x509.oid import NameOID

key = ec.generate_private_key(ec.SECP256R1())
name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, "127.0.0.1")])
now = datetime.now(timezone.utc)
certificate = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
               .public_key(key.public_key()).serial_number(x509.random_serial_number())
               .not_valid_before(now - timedelta(minutes=5)).not_valid_after(now + timedelta(hours=1))
               .add_extension(x509.SubjectAlternativeName([x509.IPAddress(ip_address("127.0.0.1"))]), critical=False)
               .sign(key, hashes.SHA256()))
Path(os.environ["WEBHOOK_TEST_CERT"]).write_bytes(certificate.public_bytes(serialization.Encoding.PEM))
Path(os.environ["WEBHOOK_TEST_KEY"]).write_bytes(key.private_bytes(
    serialization.Encoding.PEM, serialization.PrivateFormat.PKCS8, serialization.NoEncryption()))
'@ | py -3.13 -
    if ($LASTEXITCODE -ne 0) { throw '隔离 HTTPS 证书生成失败' }
    $javaHome=if($env:JAVA_HOME){$env:JAVA_HOME}else{'D:\APP\java\java_21'}
    & "$javaHome/bin/keytool.exe" -importcert -noprompt -alias webhook-test -file "$env:WEBHOOK_TEST_CERT" -keystore (Join-Path $fixture.FullName 'trust.p12') -storetype PKCS12 -storepass testonly
    if ($LASTEXITCODE -ne 0) { throw '隔离 HTTPS 信任库生成失败' }
    $env:JDK_JAVA_OPTIONS="-Djavax.net.ssl.trustStore=../.local/$fixtureName/trust.p12 -Djavax.net.ssl.trustStorePassword=testonly"
    $env:KNOWLEDGE_WEBHOOK_ENABLED='true'
    $env:KNOWLEDGE_WEBHOOK_DESTINATION='https://127.0.0.1:8097/events'
    $env:KNOWLEDGE_WEBHOOK_SECRET=(& py -3.13 -c 'import secrets; print(secrets.token_urlsafe(32))')
    if ($LASTEXITCODE -ne 0) { throw '测试密钥生成失败' }
    $script=if($Acceptance){'webhook-acceptance-e2e.cjs'}else{'webhooks-e2e.cjs'}
    & ./tools/run-e2e.ps1 -Script $script
} finally {
    foreach ($name in $vars) {
        if ($null -eq $previous[$name]) {
            Remove-Item -LiteralPath "Env:$name" -ErrorAction SilentlyContinue
        } else {
            [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process')
        }
    }
    if ($fixture) {
        foreach ($name in @('cert.pem','key.pem','trust.p12')) {
            $file=Join-Path $fixture.FullName $name
            if (Test-Path -LiteralPath $file -PathType Leaf) { Remove-Item -LiteralPath $file }
        }
        Remove-Item -LiteralPath $fixture.FullName
    }
    Pop-Location
}
