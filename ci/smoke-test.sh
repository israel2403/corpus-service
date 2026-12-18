#!/bin/sh
# Starts the built image against a throwaway MongoDB: health must be UP and the API must refuse
# an anonymous request.
# Kafka is off; the integration tests cover it.
set -eu
: "${IMAGE_REF:?Set IMAGE_REF}"
curl_image=curlimages/curl:8.17.0@sha256:935d9100e9ba842cdb060de42472c7ca90cfe9a7c96e4dacb55e79e560b3ff40
run_id="corpus-smoke-${BUILD_NUMBER:-local}-$$"
db="$run_id-db"
app="$run_id-app"
mkdir -p build/ci-reports
cleanup() {
    docker logs "$app" >build/ci-reports/smoke-application.log 2>&1 || true
    docker rm -fv "$app" "$db" >/dev/null 2>&1 || true
    docker network rm "$run_id" >/dev/null 2>&1 || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' HUP TERM
docker network create "$run_id" >/dev/null
# OPENSSL_FORCE_FIPS_MODE=0: the CI host runs in FIPS mode (as in the cluster's StatefulSet).
docker run -d --name "$db" --network "$run_id" --network-alias mongo \
    -e OPENSSL_FORCE_FIPS_MODE=0 mongo:8.0.40-noble >/dev/null
attempt=0
until docker exec "$db" mongosh --quiet --eval 'db.adminCommand({ping: 1}).ok' >/dev/null 2>&1; do
    attempt=$((attempt + 1))
    [ "$attempt" -lt 60 ] || { echo 'MongoDB did not become ready' >&2; exit 1; }
    sleep 2
done
docker run -d --name "$app" --network "$run_id" --network-alias app \
    --read-only --tmpfs /tmp:rw,nosuid,size=128m --cap-drop ALL \
    --security-opt no-new-privileges:true \
    -e CORPUS_MONGODB_URI=mongodb://mongo:27017/corpus \
    -e CORPUS_KAFKA_ENABLED=false \
    -e IDENTITY_JWKS_URI=http://app:8080/no-jwks \
    "$IMAGE_REF" >/dev/null
docker run --rm --network "$run_id" "$curl_image" \
    --fail --silent --show-error --retry 60 --retry-all-errors --retry-delay 2 \
    --retry-max-time 180 http://app:8080/actuator/health/readiness \
    >build/ci-reports/smoke-health.json
grep -Eq '"status"[[:space:]]*:[[:space:]]*"UP"' build/ci-reports/smoke-health.json
status=$(docker run --rm --network "$run_id" "$curl_image" \
    --silent --output /dev/null --write-out '%{http_code}' \
    -H 'Accept: application/vnd.api+json' http://app:8080/api/v1/corpus)
[ "$status" = 401 ] || { echo "Expected HTTP 401, received $status" >&2; exit 1; }
