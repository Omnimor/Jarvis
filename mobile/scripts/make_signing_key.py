"""Creates the signing key that makes every Jarvis Mobile build install over the previous one.

Run it once on your own computer (it needs Python 3.9+ and the `cryptography` package):

    python -m pip install cryptography
    python mobile/scripts/make_signing_key.py

It writes three files to a folder outside the repository (default: ~/jarvis-signing):

* jarvis-signing.p12                   the key itself. Keep a backup: a build signed with another key
                                       only installs after uninstalling Jarvis.
* JARVIS_SIGNING_KEYSTORE_B64.txt      paste into the GitHub secret of the same name
* JARVIS_SIGNING_PASSWORD.txt          paste into the GitHub secret of the same name

The GitHub page for secrets: the repository's Settings > Secrets and variables > Actions >
New repository secret. Never commit these files: anyone holding the key can sign an APK that installs
as an "update" over Jarvis.
"""

from __future__ import annotations

import argparse
import base64
import datetime
import secrets
import sys
from pathlib import Path

ALIAS = "jarvis"  # the key alias that mobile/app/build.gradle.kts expects


def make_keystore(password: str) -> bytes:
    """Returns a PKCS#12 keystore holding a new RSA key and its self-signed certificate."""
    from cryptography import x509
    from cryptography.hazmat.primitives import hashes
    from cryptography.hazmat.primitives.asymmetric import rsa
    from cryptography.hazmat.primitives.serialization import BestAvailableEncryption, pkcs12
    from cryptography.x509.oid import NameOID

    key = rsa.generate_private_key(public_exponent=65537, key_size=3072)
    name = x509.Name(
        [
            x509.NameAttribute(NameOID.COMMON_NAME, "Jarvis Mobile"),
            x509.NameAttribute(NameOID.ORGANIZATION_NAME, "Jarvis"),
        ]
    )
    now = datetime.datetime.now(datetime.timezone.utc)
    certificate = (
        x509.CertificateBuilder()
        .subject_name(name)
        .issuer_name(name)
        .public_key(key.public_key())
        .serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(days=1))
        .not_valid_after(now + datetime.timedelta(days=365 * 30))
        .sign(key, hashes.SHA256())
    )
    return pkcs12.serialize_key_and_certificates(
        ALIAS.encode(), key, certificate, None, BestAvailableEncryption(password.encode())
    )


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument(
        "--out",
        type=Path,
        default=Path.home() / "jarvis-signing",
        help="folder for the key files (default: %(default)s); keep it outside the repository",
    )
    args = parser.parse_args(argv)

    try:
        import cryptography  # noqa: F401
    except ImportError:
        print("This script needs the 'cryptography' package: python -m pip install cryptography", file=sys.stderr)
        return 1

    out: Path = args.out.expanduser().resolve()
    keystore_path = out / "jarvis-signing.p12"
    if keystore_path.exists():
        print(f"{keystore_path} already exists; not replacing it (it may be the key your phone knows).", file=sys.stderr)
        return 1
    out.mkdir(parents=True, exist_ok=True)

    password = secrets.token_urlsafe(24)
    keystore = make_keystore(password)
    keystore_path.write_bytes(keystore)
    (out / "JARVIS_SIGNING_KEYSTORE_B64.txt").write_text(base64.b64encode(keystore).decode("ascii"), encoding="ascii")
    (out / "JARVIS_SIGNING_PASSWORD.txt").write_text(password, encoding="ascii")

    print(f"Signing key written to {out}")
    print("Now add two repository secrets on GitHub (Settings > Secrets and variables > Actions >")
    print("New repository secret), pasting each file's whole content as the value:")
    print("  JARVIS_SIGNING_KEYSTORE_B64   from JARVIS_SIGNING_KEYSTORE_B64.txt")
    print("  JARVIS_SIGNING_PASSWORD       from JARVIS_SIGNING_PASSWORD.txt")
    print("Keep jarvis-signing.p12 safe and never commit these files.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
