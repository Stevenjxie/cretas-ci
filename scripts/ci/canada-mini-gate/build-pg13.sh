#!/bin/bash
# canada-mini 上构建 PostgreSQL 13.23 + pgvector 0.8.7 到 /Users/Shared/cretas-pg13 (以 rex 运行, 不要 sudo)。
# 用途: 仓库变量 CI_RUNNER_ALL_MINI=1 时 source-hygiene.yml 的 PG13 迁移兼容作业落在 mini 上,
# macOS 自建 runner 不支持 services 容器, 作业自己用这里的二进制在 RUNNER_TEMP 起临时库。
# 为什么源码构建: brew 的 postgresql@13 于 2026-03-01 停用 (upstream EOL), brew install 直接拒绝。
# 版本与托管侧镜像 pgvector/pgvector:pg13 (PostgreSQL 13.23) 对齐。源码包按官方 .sha256 / brew 记录的 sha256 校验。
set -euo pipefail
export PATH=/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin
PREFIX=/Users/Shared/cretas-pg13
SRC=/Users/rex/gh-gate/pg13-src
V=13.23
mkdir -p "$SRC"; cd "$SRC"
curl -fsSL --retry 3 -o postgresql-$V.tar.bz2 https://ftp.postgresql.org/pub/source/v$V/postgresql-$V.tar.bz2
curl -fsSL --retry 3 -o postgresql-$V.tar.bz2.sha256 https://ftp.postgresql.org/pub/source/v$V/postgresql-$V.tar.bz2.sha256
want=$(awk '{print $1}' postgresql-$V.tar.bz2.sha256)
got=$(shasum -a 256 postgresql-$V.tar.bz2); got=${got%% *}
[ -n "$want" ] && [ "$want" = "$got" ] || { echo "postgresql sha256 mismatch want=$want got=$got"; exit 1; }
rm -rf "postgresql-$V"; tar xjf postgresql-$V.tar.bz2
( cd "postgresql-$V" && ./configure --prefix="$PREFIX" --without-readline --without-icu > ../configure.log 2>&1 \
  && make -j8 > ../make.log 2>&1 && make install > ../install.log 2>&1 )
# pgvector: 版本和 sha256 取 brew 的 pgvector 公式 (brew fetch -s 在 brew 7.0.6 上报错, 直接下)
meta=$(brew info --json=v2 pgvector)
url=$(printf '%s' "$meta" | python3 -c 'import json,sys; print(json.load(sys.stdin)["formulae"][0]["urls"]["stable"]["url"])')
want=$(printf '%s' "$meta" | python3 -c 'import json,sys; print(json.load(sys.stdin)["formulae"][0]["urls"]["stable"]["checksum"])')
curl -fsSL --retry 3 -o pgvector.tar.gz "$url"
got=$(shasum -a 256 pgvector.tar.gz); got=${got%% *}
[ -n "$want" ] && [ "$want" = "$got" ] || { echo "pgvector sha256 mismatch want=$want got=$got"; exit 1; }
rm -rf pgvector-src; mkdir pgvector-src; tar xzf pgvector.tar.gz -C pgvector-src --strip-components 1
( cd pgvector-src && make PG_CONFIG="$PREFIX/bin/pg_config" OPTFLAGS="" > ../pgvector-make.log 2>&1 \
  && make PG_CONFIG="$PREFIX/bin/pg_config" install > ../pgvector-install.log 2>&1 )
chmod -R a+rX "$PREFIX"
"$PREFIX/bin/postgres" --version
ls -l "$PREFIX/share/postgresql/extension/vector.control" "$PREFIX/lib/postgresql/vector.so"
echo "READING: PG13_BUILD postgres=$V pgvector_url=$url"
