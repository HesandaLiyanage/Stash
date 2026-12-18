#!/usr/bin/env bash
set -euo pipefail
export AWS_ENDPOINT_URL=http://localhost:9000 AWS_DEFAULT_REGION=us-east-1 AWS_MAX_ATTEMPTS=1 AWS_PAGER=""
bucket=stash-compat-$(date +%s)
dir=$(mktemp -d)
set -x
aws s3 mb s3://"$bucket"
aws s3 ls
aws s3api head-bucket --bucket "$bucket"
for size in 1024 7340032 104857600; do
  head -c "$size" /dev/urandom > "$dir/src"
  aws s3 cp "$dir/src" "s3://$bucket/$size" --metadata origin=cli --no-progress
  aws s3api head-object --bucket "$bucket" --key "$size"
  aws s3 cp "s3://$bucket/$size" "$dir/dst" --no-progress
  shasum -a 256 "$dir/src" "$dir/dst"
  cmp "$dir/src" "$dir/dst"
  echo "PASS roundtrip $size"
done
aws s3 ls "s3://$bucket/"
aws s3 ls "s3://$bucket/" --recursive
aws s3api get-object --bucket "$bucket" --key 104857600 --range bytes=1048575-1048577 "$dir/range"
dd if="$dir/src" bs=1 skip=1048575 count=3 of="$dir/slice"
shasum -a 256 "$dir/range" "$dir/slice"
cmp "$dir/slice" "$dir/range"
aws s3 rm "s3://$bucket/" --recursive
aws s3 rb "s3://$bucket"
rm "$dir"/{src,dst,range,slice}
rmdir "$dir"
echo PASS
