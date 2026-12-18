# AWS account setup

Prepare these resources once for all [campaigns](README.md). Run the commands
from the repository root in one Bash session. Replace `dev` with your AWS
profile and fill in the angle-bracketed values before running a command.
Keep account-specific files outside the checkout.

If a resource already exists, inspect it and reuse its ID. Skip its create
step and any role attachment or security group rule already in place.
Putting an inline policy, parameter or lifecycle configuration replaces the
current value. Review the existing configuration before updating it.

## IAM policies

Resolve `<account-id>` in both policy templates and bucket names using the
same profile you will use for setup. Check that the returned account is the
intended one. Render the policies in the shell so the files stay portable.

```bash
account_id=$(aws sts get-caller-identity --query Account --output text --profile dev)
render_policy() {
  sed "s/<account-id>/${account_id:?}/g" "tools/re2-benchmark/aws/$1"
}
```

## Worker profile

The [worker profile](REFERENCE.md#worker-profile), which every worker runs under:

```bash
aws iam create-role --profile dev --role-name regulator-benchmark-worker \
  --assume-role-policy-document '{"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
    "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}'
aws iam put-role-policy --profile dev --role-name regulator-benchmark-worker \
  --policy-name regulator-benchmark-worker \
  --policy-document "$(render_policy worker-policy.json)"
aws iam create-instance-profile --profile dev --instance-profile-name regulator-benchmark-worker
aws iam add-role-to-instance-profile --profile dev --instance-profile-name regulator-benchmark-worker \
  --role-name regulator-benchmark-worker
```

## Control host profile

The [control host](README.md#control-host) profile, which may launch, describe, and end
workers, pass the worker role, read and write the campaign buckets and create
one for `add-region`, write and read campaign root archives under `campaigns/`
in the archive bucket but never delete them, read the network parameter, and
keep the campaign's Grafana credentials; `control-host/control-host-policy.json`
is its policy, and Session Manager's managed policy gives the shell fallback. A
host can archive its root for `finish` only once the role carries the policy
with its archive statements, so re-run the `put-role-policy` command below
after the policy changes:

```bash
aws iam create-role --profile dev --role-name regulator-benchmark-control-host \
  --assume-role-policy-document '{"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
    "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}'
aws iam put-role-policy --profile dev --role-name regulator-benchmark-control-host \
  --policy-name regulator-benchmark-control-host \
  --policy-document "$(render_policy control-host/control-host-policy.json)"
aws iam attach-role-policy --profile dev --role-name regulator-benchmark-control-host \
  --policy-arn arn:aws:iam::aws:policy/AmazonSSMManagedInstanceCore
aws iam create-instance-profile --profile dev --instance-profile-name regulator-benchmark-control-host
aws iam add-role-to-instance-profile --profile dev --instance-profile-name regulator-benchmark-control-host \
  --role-name regulator-benchmark-control-host
```

## Private network

Store the network description in the SSM parameter
`/regulator-benchmark/control-host-network` in `us-west-2`. A VPN subnet
router into the VPC forwards only TCP 443. The internal Network Load Balancer
serves Grafana over TLS on that port, and the host accepts SSH on the same
port at its own address. Create `<network.json>` outside the checkout.
Start with the identifiers for the existing network.

```json
{"vpc": "vpc-<id>", "subnets": ["subnet-<id>", "subnet-<id>"],
 "ingress_cidr": "<cidr>", "zone": "<hosted-zone-id>", "record": "<name>"}
```

- `vpc`: the VPC containing the private subnets reachable through the VPN.
- `subnets`: only the private subnets of that VPC the router carries; their
  outbound traffic goes through the VPC's NAT gateway. A host in a subnet the
  router does not carry is unreachable.
- `ingress_cidr`: the VPC's CIDR, where VPN traffic arrives from the
  router.
- `zone`: the ID of the private Route 53 hosted zone associated with the VPC.
- `record`: the fully qualified name in that zone that names the load
  balancer, covered by the account's wildcard certificate, so Grafana keeps
  the URL `https://<record>` across host replacements.

### Security groups

The steps below create the rest, each shared by every campaign's control host,
and add their IDs to the file. On a re-run, a `create-*` command fails for a
resource that exists; describe it instead. The control host's security group,
`regulator-benchmark-control-host`, and the load balancer's,
`regulator-benchmark-control-nlb`, both in that VPC:

```bash
field() { python3 -c 'import json, sys; print(json.load(open(sys.argv[1]))[sys.argv[2]])' <network.json> "$1"; }
host_group=$(aws ec2 create-security-group --profile dev --region us-west-2 \
  --group-name regulator-benchmark-control-host --vpc-id "$(field vpc)" \
  --description "regulator-benchmark control host: ssh and Grafana from the subnet router" \
  --tag-specifications 'ResourceType=security-group,Tags=[{Key=Project,Value=regulator-benchmark}]' \
  --query GroupId --output text)
balancer_group=$(aws ec2 create-security-group --profile dev --region us-west-2 \
  --group-name regulator-benchmark-control-nlb --vpc-id "$(field vpc)" \
  --description "Regulator campaign Grafana load balancer: TLS from the VPC" \
  --tag-specifications 'ResourceType=security-group,Tags=[{Key=Project,Value=regulator-benchmark}]' \
  --query GroupId --output text)
```

The load balancer's group admits tcp 443 from `ingress_cidr` and sends only
tcp 3000 to the host's group. The host's group admits only tcp 443, ssh, from
`ingress_cidr` and tcp 3000, Grafana, from the load balancer's group, and
launch refuses a group that admits anything else:

```bash
aws ec2 authorize-security-group-ingress --profile dev --region us-west-2 --group-id "$balancer_group" \
  --protocol tcp --port 443 --cidr "$(field ingress_cidr)"
aws ec2 revoke-security-group-egress --profile dev --region us-west-2 --group-id "$balancer_group" \
  --protocol all --cidr 0.0.0.0/0
aws ec2 authorize-security-group-egress --profile dev --region us-west-2 --group-id "$balancer_group" \
  --ip-permissions "IpProtocol=tcp,FromPort=3000,ToPort=3000,UserIdGroupPairs=[{GroupId=$host_group}]"
aws ec2 authorize-security-group-ingress --profile dev --region us-west-2 --group-id "$host_group" \
  --protocol tcp --port 443 --cidr "$(field ingress_cidr)"
aws ec2 authorize-security-group-ingress --profile dev --region us-west-2 --group-id "$host_group" \
  --protocol tcp --port 3000 --source-group "$balancer_group"
```

### Load balancer and DNS

The internal load balancer, `regulator-control`, in the router's subnets with
cross-zone balancing on, so it reaches a host in either subnet's zone; its
target group, `regulator-control-grafana`, forwarding tcp 3000 to instances
and checking Grafana's health over HTTP; and its TLS listener on 443 with the
account's wildcard certificate for `<record>`:

```bash
balancer=$(aws elbv2 create-load-balancer --profile dev --region us-west-2 --name regulator-control \
  --type network --scheme internal --subnets <subnet-id> <subnet-id> --security-groups "$balancer_group" \
  --tags Key=Project,Value=regulator-benchmark --query 'LoadBalancers[0].LoadBalancerArn' --output text)
aws elbv2 modify-load-balancer-attributes --profile dev --region us-west-2 --load-balancer-arn "$balancer" \
  --attributes Key=load_balancing.cross_zone.enabled,Value=true
target_group=$(aws elbv2 create-target-group --profile dev --region us-west-2 \
  --name regulator-control-grafana --protocol TCP --port 3000 --vpc-id "$(field vpc)" --target-type instance \
  --health-check-protocol HTTP --health-check-path /api/health --health-check-interval-seconds 10 \
  --healthy-threshold-count 2 --unhealthy-threshold-count 2 --matcher HttpCode=200 \
  --tags Key=Project,Value=regulator-benchmark --query 'TargetGroups[0].TargetGroupArn' --output text)
certificate=$(aws acm list-certificates --profile dev --region us-west-2 \
  --query "CertificateSummaryList[?DomainName=='<wildcard-domain>'].CertificateArn | [0]" --output text)
listener=$(aws elbv2 create-listener --profile dev --region us-west-2 --load-balancer-arn "$balancer" \
  --protocol TLS --port 443 --certificates CertificateArn="$certificate" \
  --ssl-policy ELBSecurityPolicy-TLS13-1-2-2021-06 \
  --default-actions Type=forward,TargetGroupArn="$target_group" \
  --query 'Listeners[0].ListenerArn' --output text)
```

The record is a permanent alias of the load balancer. The launch and
`control-host replace` register each new host in the target group, and
`replace` deregisters every earlier host of its campaign, including one that
terminated on its own; `teardown` deregisters the campaign's hosts, waits
until the load balancer has drained them, and leaves the record, the load
balancer, and the target group:

```bash
aws elbv2 describe-load-balancers --profile dev --region us-west-2 --load-balancer-arns "$balancer" \
  --query 'LoadBalancers[0].[DNSName, CanonicalHostedZoneId]' --output text
aws route53 change-resource-record-sets --profile dev --hosted-zone-id "$(field zone)" --change-batch \
  '{"Changes": [{"Action": "UPSERT", "ResourceRecordSet": {"Name": "<record>", "Type": "A", "AliasTarget": {
    "DNSName": "<load-balancer-dns-name>", "HostedZoneId": "<load-balancer-hosted-zone-id>",
    "EvaluateTargetHealth": false}}}]}'
```

### Network parameter

Add the IDs to `<network.json>`, which then holds every key launch reads, and
put it in the parameter:

```json
{"vpc": "vpc-<id>", "subnets": ["subnet-<id>", "subnet-<id>"],
 "ingress_cidr": "<cidr>", "zone": "<hosted-zone-id>", "record": "<name>",
 "security_group": "<host-group-id>", "load_balancer_security_group": "<balancer-group-id>",
 "target_group": "<target-group-arn>", "load_balancer": "<load-balancer-arn>",
 "listener": "<listener-arn>", "certificate": "<certificate-arn>"}
```

```bash
aws ssm put-parameter --profile dev --region us-west-2 --overwrite --type String \
  --name /regulator-benchmark/control-host-network --value file://<network.json>
```

## Regional transfer buckets

Workers use public subnets in each launch region's default VPC. Prepare a
bucket in each launch region and in `us-west-2` for the control host's
inputs. Use `regulator-benchmark-${account_id}-<region>` for `<bucket>`.

Keep each bucket private, encrypted and tagged. Apply the lifecycle rules
in the [bucket layout](REFERENCE.md#launch-regions-and-purchase).
`add-region` creates one the same way. Omit `--create-bucket-configuration`
in `us-east-1`.

```bash
aws s3api create-bucket --profile dev --bucket <bucket> --region <region> \
  --create-bucket-configuration LocationConstraint=<region>
aws s3api put-public-access-block --profile dev --bucket <bucket> --region <region> \
  --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws s3api put-bucket-encryption --profile dev --bucket <bucket> --region <region> \
  --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"},"BucketKeyEnabled":true}]}'
aws s3api put-bucket-tagging --profile dev --bucket <bucket> --region <region> \
  --tagging 'TagSet=[{Key=Project,Value=regulator-benchmark}]'
aws s3api put-bucket-lifecycle-configuration --profile dev --bucket <bucket> --region <region> \
  --lifecycle-configuration file://tools/re2-benchmark/aws/bucket-lifecycle.json
```

Put the lifecycle configuration on every existing campaign bucket as well,
which replaces whatever rules it had; this lists them with their regions:

```bash
aws s3api list-buckets --profile dev --prefix "regulator-benchmark-${account_id}-" \
  --query 'Buckets[].[Name,BucketRegion]' --output text
```

Objects outside `shared/` and `campaigns/` have no expiry rule. Review
them separately before deleting anything.

## Private archive bucket

The private archive bucket,
`regulator-benchmark-archive-<account-id>-us-west-2`, keeps each finished
campaign's raw root, which `finish` writes there, in Glacier Instant
Retrieval. Create it once at account setup, private and encrypted as the
campaign buckets are. It is not a campaign bucket, so neither of
`bucket-lifecycle.json`'s expiry rules reaches it, and `finish` refuses it
while an enabled lifecycle rule would expire an archive or move it out of
Glacier Instant Retrieval. Its only rule aborts incomplete multipart uploads
after 7 days, since an upload whose abort failed leaves parts S3 bills until
then:

```bash
archive="regulator-benchmark-archive-${account_id}-us-west-2"
aws s3api create-bucket --profile dev --bucket "$archive" --region us-west-2 \
  --create-bucket-configuration LocationConstraint=us-west-2
aws s3api put-public-access-block --profile dev --bucket "$archive" --region us-west-2 \
  --public-access-block-configuration \
  BlockPublicAcls=true,IgnorePublicAcls=true,BlockPublicPolicy=true,RestrictPublicBuckets=true
aws s3api put-bucket-encryption --profile dev --bucket "$archive" --region us-west-2 \
  --server-side-encryption-configuration \
  '{"Rules":[{"ApplyServerSideEncryptionByDefault":{"SSEAlgorithm":"AES256"},"BucketKeyEnabled":true}]}'
aws s3api put-bucket-lifecycle-configuration --profile dev --bucket "$archive" --region us-west-2 \
  --lifecycle-configuration '{"Rules":[{"ID":"AbortIncompleteUploads","Status":"Enabled",
    "Filter":{"Prefix":""},"AbortIncompleteMultipartUpload":{"DaysAfterInitiation":7}}]}'
```
