#!/bin/sh
set -eu
directory=/opt/zhixu-pilot/private/tls
stamp=/run/zhixu-public/certificate.sha256
systemctl is-active --quiet zhixu-public.service || exit 0
set -- "$directory/fullchain.pem" "$directory/hostname" "$directory/privkey.pem"
if [ -f "$directory/ca.pem" ]; then
    set -- "$@" "$directory/ca.pem"
fi
umask 077
sha256sum "$@" > "$stamp.next"
if ! cmp -s "$stamp.next" "$stamp"; then
    systemctl reload zhixu-public.service
    mv "$stamp.next" "$stamp"
else
    rm "$stamp.next"
fi
