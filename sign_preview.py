"""Sign only the local preview variant. Keep the preview key protected by Windows DPAPI."""
import datetime as dt
import secrets
import subprocess
import sys
import tempfile
from pathlib import Path

import win32crypt
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.serialization import pkcs12
from ci.artifacts import install

tools, apk = map(Path, sys.argv[1:])
app_id = b"studio.minigames.codexremote.preview"
manifest = subprocess.check_output([tools/"aapt.exe", "dump", "badging", apk]).splitlines()[0]
if manifest.split(b"'")[1] != app_id:
    sys.exit("Only the preview build may use this key.")
keyfile = Path(__file__).resolve().parent.parent / "local-preview-key.dpapi"
if not keyfile.exists():
    key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    now = dt.datetime.now(dt.timezone.utc)
    name = x509.Name([x509.NameAttribute(x509.NameOID.COMMON_NAME,"Codex Remote Local Preview")])
    cert = (x509.CertificateBuilder().subject_name(name).issuer_name(name)
            .public_key(key.public_key()).serial_number(x509.random_serial_number())
            .not_valid_before(now - dt.timedelta(days=1)).not_valid_after(now + dt.timedelta(days=730))
            .sign(key, hashes.SHA256()))
    password = secrets.token_hex(24).encode()
    bundle = pkcs12.serialize_key_and_certificates(b"preview",key,cert,None,serialization.BestAvailableEncryption(password))
    with keyfile.open("xb") as fp:
        fp.write(win32crypt.CryptProtectData(password+b"\n"+bundle, "Local Android preview",None,None,None,0))
password, bundle = win32crypt.CryptUnprotectData(keyfile.read_bytes(),None,None,None,0)[1].split(b"\n",1)
version = manifest.split(b"versionName='")[1].split(b"'")[0].decode()
signer = ["java","-jar",tools/"lib/apksigner.jar"]
with tempfile.TemporaryDirectory(dir=keyfile.parent) as tmp:
    signed = Path(tmp) / f"CodexRemote-{version}-preview.apk"
    p12 = Path(tmp)/"preview.p12"
    p12.write_bytes(bundle)
    subprocess.run(signer+["sign","--ks",p12,"--ks-type","PKCS12","--ks-pass","stdin",
                            "--v4-signing-enabled","false","--out",signed,apk],input=password+b"\n",check=True)
    subprocess.run(signer+["verify","--verbose",signed],check=True)
    install(signed, apk.parent)
