# The box agents work in. No network at run time, so everything they need is installed here.
FROM ubuntu:24.04
ARG HTTPS_PROXY
# A CA for a TLS-inspecting proxy, or an empty file. With one, apt goes over https through HTTPS_PROXY.
COPY extra-ca.crt /etc/cycletime-extra-ca.crt
RUN set -eux; \
    if [ -s /etc/cycletime-extra-ca.crt ]; then \
      printf 'Acquire::https::CaInfo "/etc/cycletime-extra-ca.crt";\n' > /etc/apt/apt.conf.d/99build; \
      if [ -n "${HTTPS_PROXY:-}" ]; then \
        printf 'Acquire::https::Proxy "%s";\n' "$HTTPS_PROXY" >> /etc/apt/apt.conf.d/99build; \
      fi; \
      sed -i -E 's#http://(archive|security)\.ubuntu\.com#https://\1.ubuntu.com#g' /etc/apt/sources.list.d/ubuntu.sources; \
    fi; \
    apt-get update; \
    apt-get install -y --no-install-recommends \
      bash ca-certificates coreutils diffutils file gawk gcc g++ git golang-go jq libc6-dev make nodejs python3 sqlite3 unzip xxd; \
    rm -rf /var/lib/apt/lists/* /etc/apt/apt.conf.d/99build /etc/cycletime-extra-ca.crt
ENV PYTHONDONTWRITEBYTECODE=1 GOCACHE=/tmp/go-cache GOPATH=/tmp/go GOFLAGS=-buildvcs=false GOTOOLCHAIN=local
WORKDIR /work
