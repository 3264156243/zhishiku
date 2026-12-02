#!/bin/sh
set -eu
certificate=/opt/agent-life-staging/tls/config/live/agent-life-ip/fullchain.pem
stamp=/run/zhixu-public/certificate.sha256
systemctl is-active --quiet zhixu-public.service || exit 0
openssl x509 -in "$certificate" -checkend 0 -noout
sha256sum "$certificate" > "$stamp.next"
if ! cmp -s "$stamp.next" "$stamp"; then
    systemctl reload zhixu-public.service
    mv "$stamp.next" "$stamp"
else
    rm "$stamp.next"
fi
