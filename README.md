# directory-service-tf

LDAP schema for a Canonical Identity (CI) person directory, defined once in YAML and
generated for Active Directory (self-managed, AWS Managed Microsoft AD, Google Cloud
Managed Microsoft AD) and OpenDJ-family directories (OpenDJ, PingDirectory).

## Layout

| Path | Purpose |
|---|---|
| `config/schema.yaml` | The schema: attribute types, object classes, OID arcs, search flags and profiles. The header comments document every key. |
| `config/dit.ldif` | The starter directory tree: the OUs for people, SOR records, groups, change requests, the changelog and so on. See [Creating the directory tree](#creating-the-directory-tree). |
| `generator/GenerateSchema.groovy` | Validates the YAML and writes schema files for each target. |
| `build/schema/` | Generated output. Regenerate rather than editing by hand. |
| `terraform/aws/` | Terraform for AWS Managed Microsoft AD: reusable modules and a complete example. |

## Generating schema

Requires Groovy 5 or 6 (the `groovy-yaml` module ships with it). Run from the project root:

```bash
groovy generator/GenerateSchema.groovy -t all -d corp.example.com
```

| Option | Meaning |
|---|---|
| `-t`, `--target` | `ad`, `opendj` or `all`. Defaults to `schemaType` in the YAML. |
| `-d`, `--domain` | The directory's DNS domain, used for the schema DN. Required for `ad` (and so `all`). |
| `-p`, `--profile` | Generate a named subset from `profiles` in the YAML, such as `corporate`. |
| `-o`, `--out` | Output directory. Defaults to `build/schema`. |
| `-b`, `--backend` | OpenDJ/Ping backend for index creation. Defaults to `userRoot`. |

### Targets

**`ad`** writes `ad/ci-schema.ldf`, one file for every way AD schema is applied. It uses
the real schema DN, LF line endings and no comments, since the cloud services document
no comment support.

| Directory | How to apply it |
|---|---|
| Self-managed AD | `ldifde -i -k -f ci-schema.ldf` as a member of Schema Admins, against the schema master. |
| AWS Managed Microsoft AD | Directory Service console (Maintenance > Schema extensions) or the `StartSchemaExtension` API. |
| Google Cloud Managed Microsoft AD | `gcloud active-directory domains extend-schema DOMAIN --ldif-file=ci-schema.ldf --description=...` |

**`opendj`** writes `opendj/99-ci-schema.ldif` for any OpenDJ-family directory, plus an
index batch file per product, since their `dsconfig` subcommands differ.

| Directory | How to apply it |
|---|---|
| OpenDJ | Copy the schema file into `db/schema/` and restart, then `dsconfig --batchFilePath ci-indexes-opendj.dsconfig`. |
| PingDirectory | Copy the schema file into `config/schema/` and restart, then `dsconfig --batch-file ci-indexes-ping.dsconfig`. |

### Person and SOR records

A person's data arrives as several System of Record (SOR) records (HR, a "sundry"
record with a photo and assistant, and so on), each holding different parts. The
schema therefore keeps `must` to the record's ID and is generous with `may`:
optional attributes cost nothing, while leaving one out means a permanent schema
change later. Organizations trim or extend the lists in `config/schema.yaml`.

| Class | OpenDJ / PingDirectory | Active Directory |
|---|---|---|
| `ciPerson` | Auxiliary, added to `inetOrgPerson` entries (and `eduPerson` and the like), which supply the standard person attributes. Requires `ciID`. | Structural, subclass of `organizationalPerson` (AD's `inetOrgPerson` is an account class). Requires `ciID`. |
| `ciSORRecord` | Structural and stand-alone, so SOR records are found as such and stay out of person searches. Requires `ciSORID`. | Same. |

Both can hold every ci attribute (except the parent org unit attributes) and the
standard person attributes from RFC 4519 and RFC 2798, apart from credentials
(`userPassword`, `userCertificate`, `userSMIMECertificate`, `userPKCS12`). Person
records are named `cn=<ciID>` in AD. SOR records are named by `ciSORID` itself
(`ciSORID=wd-12345`), which always carries the SOR's code as a prefix.

### Change records

AD has no changelog, so the save/sync process writes one `ciChangeRecord` entry per
change, right after making the change, in the spirit of draft-good-ldap-changelog (and
of how the UnboundID in-memory directory server keeps its changelog). Each record holds
the target's DN (`ciChangeTarget`, as a string, so it keeps the DN as it was), the time
and type of change, the change itself as binary LDIF (`ciChanges`), who made it and why
(`ciModifiersName`, `ciModifyReason`), and every ciID or DN affected
(`ciChangeSubject`): the target, plus members added to or removed from a group. That
makes questions like "why did this person lose access to these groups on 12/15?" one
search:

```
(&(objectClass=ciChangeRecord)(ciChangeSubject=<ciID>)(ciChangeTime>=20261215000000Z))
```

Records are named `cn=<time>-<uuid>` under `ou=changelog`. Old ones are
deleted by a job, or expire by themselves in AD. Writing
them is best-effort: a failure is logged but does not fail the change itself.
A change carried out from an approved request names that request in `ciRequest`.

### Change requests

Changes that need approval, such as creating a group or changing a group's rule, are
proposed as `ciChangeRequest` entries under `ou=requests`, then applied once approved.
Users and admins only need write access to `ou=requests`: only the IDMS writes the
entries the requests change.

A request holds the proposed change as an LDIF change record (`ciChanges`), with its
type, target and subjects as in a change record, plus who asked and when
(`ciRequester`, `ciRequestTime`), the reason (`ciModifyReason`), and its status
(`ciRequestStatus`: pending, approved, rejected, applied, failed, cancelled or
expired). `ciEndDate` is when a pending request expires. A modify should delete old
values and add new ones rather than replace them, so applying a request after the
entry has changed fails instead of overwriting the newer change.

Each approval decision is a `ciApproval` entry under its request (`ciApprover`,
`ciDecision`, `ciDecisionTime`, and a comment in `ciNotes`), so a request with several
approvers or steps keeps each decision. Requests and decisions are named
`cn=<time>-<uuid>`. Approval policies, which say who must approve what, are still to
be designed.

In AD, a class can only be named in `possSuperiors` once it is in the schema cache,
so the generator adds `ciApproval`'s `possSuperiors: ciChangeRequest` after a schema
reload, then reloads again.

### Groups

A group is the directory's own kind of group with `ciGroup` added, which gives it a `ciID`:

| | Active Directory | OpenDJ / PingDirectory |
|---|---|---|
| **Object classes** | `group`, `ciGroup` | `groupOfNames`, `ciGroup` |
| **`sAMAccountName`** | The group's `ciID` | Not used |
| **`groupType`** | `8`, a universal distribution group | Not used |
| **A member's groups** | `memberOf` | `isMemberOf` |
| **Including nested groups** | `(memberOf:1.2.840.113556.1.4.1941:=<group DN>)` | Included in `isMemberOf` |

AD wants a `sAMAccountName` that is unique in the whole domain. With the `ciID` there, the
name can repeat, so every app can have a `cn=read only`. Give group IDs a prefix of their
own, such as `g`, so that they are not mistaken for people's.

Set `groupType` on every group: without it AD makes a security group, and someone could then
grant Windows permissions to what is only a role in an app.

`(&(objectClass=ciGroup)(member=<DN>))` finds someone's direct groups in all of them.

A `ciPerson` is not an AD account, but can be a member all the same, and `memberOf` follows,
nested groups included. This was tried on AWS Managed Microsoft AD.

`ou=app roles,ou=groups` is for apps that leave authorization to the directory: an OU per app,
and in it a group per role. The starter tree has those of the IDMS app. An app should not be
able to write its own.

### Who writes an entry

`ciAuthorizedSource` names the processes that are meant to write an entry: `IDMS_INGESTION`,
`IDMS_ENGINE`, `IDMS_UI`, or `BOOTSTRAP` for what an administrator puts there. The IDMS will
not write an entry that names others and not itself, and comparing it with the changelog shows
changes from anywhere else. It is a label, not a lock: permissions in the directory still
decide who can write. An entry whose classes do not have it, such as an OU or a group, gets
the auxiliary class `ciManagedEntry` to hold it.

### Profiles

The `corporate` profile is the minimal extension for a corporate AD forest: the
`ciAccount` and `ciGroup` auxiliary classes, which link accounts and groups synced from
this directory back to their Canonical Identity, and the attributes they use (`ciID`,
`ciLabel`, `ciMemberURL`, `ciSyncTarget` and `ciTag`). A profile uses the
same OIDs and flags as the full schema, so definitions are identical wherever they are
deployed.

```bash
groovy generator/GenerateSchema.groovy -t ad -d corp.example.com -p corporate
```

## Terraform (AWS)

Terraform builds the infrastructure and stops at the directory's front door: it does
not manage schema, OUs or entries. Those are applied over LDAP (and, for AWS schema,
through the schema extension API), using the Terraform outputs (directory ID, base DN,
DNS IPs, admin secret ARN). For now you apply them by hand, as described below; a runner
that applies them as versioned changesets is planned.

| Path | Purpose |
|---|---|
| `terraform/aws/modules/directory/` | AWS Managed Microsoft AD (Standard by default), admin secret, security logs, optional DHCP options and conditional forwarders. See its README. |
| `terraform/aws/examples/complete/` | The module in its own small VPC: `terraform apply` and you have a directory. Set `enable_ssm_host = true` for a small host to reach it through SSM Session Manager port forwarding (see `ssm_host.tf`). |

```bash
cd terraform/aws/examples/complete
cp terraform.tfvars.example terraform.tfvars
terraform init
terraform apply
```

Requires Terraform 1.4 or later and the AWS provider 6.x. Use encrypted remote state:
the directory's Admin password is in state.

### Applying the schema (AWS)

AWS Managed Microsoft AD does not let you write to the schema over LDAP; the generated
LDIF goes through the schema extension API. Generate it for the directory's domain, then
start the extension with the `directory_id` output:

```bash
groovy generator/GenerateSchema.groovy -t ad -d corp.example.com
aws ds start-schema-extension --region us-east-2 --directory-id d-xxxxxxxxxx \
    --create-snapshot-before-schema-extension \
    --ldif-content file://build/schema/ad/ci-schema.ldf --description "ci schema"
```

The call returns a `SchemaExtensionId` at once; the work runs in the background. Watch it
with `list-schema-extensions` (there is no `describe-` form, and no CLI waiter):

```bash
aws ds list-schema-extensions --region us-east-2 --directory-id d-xxxxxxxxxx \
    --query "SchemaExtensionsInfo[?SchemaExtensionId=='e-xxxxxxxxxx'].[SchemaExtensionStatus,SchemaExtensionStatusReason]"
```

What to expect:

- **The snapshot comes first and is the slow part.** The status moves from
  `CreatingSnapshot` through `UpdatingSchema` and `Replicating` to `Completed` (or
  `Failed`, with the reason in `SchemaExtensionStatusReason`).
- **The directory goes into maintenance while it runs.** The console shows "Directory
  under maintenance", saying it can take from a few minutes up to an hour and that some
  functions are unavailable meanwhile. Plan schema changes like any other maintenance.
- **An extension is all or nothing.** If any entry is rejected, the whole extension rolls
  back.
- **Each extension may only add what is not there yet.** Once applied, an entry cannot be
  added again, so a later extension must hold only the new attributes and classes (and
  changes AD allows to existing ones), not the whole file. See below.

#### Adding to a deployed schema

To extend a directory that already has the schema, name just the new entries with
`--only` (comma-separated, or repeat the option). The generator writes
`build/schema/ad/ci-schema-additions-<timestamp>.ldf` (UTC, such as
`ci-schema-additions-20261216T234500Z.ldf`), a new file on each run, which you apply
the same way:

```bash
groovy generator/GenerateSchema.groovy -t ad -d corp.example.com \
    --only ciApprover,ciDecision,ciDecisionTime,ciRequest,ciRequester,ciRequestStatus,ciRequestTime \
    --only ciChangeRequest,ciApproval
```

That's the change-request release (2026-12-16) for a directory extended before it; it
also adds `ciRequest` to the existing `ciChangeRecord`.

The manager ID release (2026-12-17) is `--only ciManagerID,ciManagerSORID`, for a
directory that already has the change-request release.

The matching and groups release (2026-12-19) is
`--only ciAuthorizedSource,ciMatchStatus,ciPriorCiID,ciManagedEntry`, for a
directory that already has the manager ID release.

- **Everything not named is taken to be in the directory already.** Name every new entry
  in the change, attributes and classes alike.
- **Existing classes get modifies.** If a class you didn't name lists a new attribute in
  its `may` (or a new class in its `possSuperiors`), the file adds it to that class, and
  the generator prints each such change.
- **A new attribute can't be required by an existing class.** AD can't add to an
  existing class's `mustContain`, so the generator refuses; put the attribute in `may`.
- **AD only.** OpenDJ-family directories take the whole `99-ci-schema.ldif` again, since
  their definitions can be replaced.

## Creating the directory tree

`config/dit.ldif` holds the starter OUs, with `@BASE_DN@` where the base DN goes. The base
entry must already exist, and so must the schema. Fill it in, then add the result with any
LDAP client. The last two `-e` parts are for Active Directory only: they make the role groups
AD's kind. Leave them out for OpenDJ or PingDirectory. The groups' IDs only have to be unique in
the domain; change them if the domain has another copy of this tree.

```bash
mkdir -p build
sed -e 's/@BASE_DN@/OU=CORP,DC=corp,DC=example,DC=com/' -e 's/^#AD //' -e '/^objectClass: groupOfNames$/d' config/dit.ldif > build/dit.ldif
ldapadd -H ldap://localhost:1389 -D "<bind DN>" -W -f build/dit.ldif
```

On AWS Managed Microsoft AD, use the `delegated_ou_dn` output as the base DN, since that OU
is where AWS lets you create entries.

## Things to know before deploying

- **OIDs are permanent.** Every entry in `schema.yaml` has an explicit `oid`, fixed since
  the first deployment (2026-11-25). Never renumber or reuse one. A new entry takes the
  next free number under its arc, wherever it sorts; if it has no `oid`, the generator
  stops and names that number.
- **AD schema additions cannot be deleted**, only disabled. `attributeID`, `governsID`,
  syntax and `isSingleValued` cannot be changed after import; `searchFlags` can.
- **Test in a non-production directory first.** AWS and GCP both snapshot before applying
  a schema extension, but the additions are still permanent in that directory.

## Transport security

How LDAP traffic is protected is left to the implementer; the Terraform here does not
impose a choice. The options on AWS Managed Microsoft AD:

- **No LDAPS, LDAP on 389 restricted by security group.** The cheapest option and fine for
  testing; simple binds and data cross the network unencrypted.
- **Kerberos signing and sealing on 389.** Encrypted, no certificates or CA needed. Clients
  need Kerberos configuration (keytab, `krb5.conf`).
  [directory-service-jar](https://github.com/lr/directory-service-jar) supports it from
  version 0.14.0.
- **LDAPS on 636 via your own enterprise CA.** AD CS on a small domain-joined Windows EC2
  instance, ideally a subordinate CA signed by the organization's existing root. Domain
  controllers then auto-enroll and renew their certificates.
- **LDAPS on 636 via AWS Private CA.** Fully managed through the AWS Private CA Connector
  for AD, but a general-purpose CA costs about $400 per month.

AWS Managed Microsoft AD does not accept an imported certificate for its domain
controllers: they must auto-enroll from an enterprise CA (AD CS or AWS Private CA).
Google Cloud's Managed Microsoft AD, by contrast, takes an uploaded PFX.

## Resources

### AWS Managed Microsoft AD

- [Extend your AWS Managed Microsoft AD schema](https://docs.aws.amazon.com/directoryservice/latest/admin-guide/ms_ad_schema_extensions.html)
- [Tutorial: Extending your AWS Managed Microsoft AD schema](https://docs.aws.amazon.com/directoryservice/latest/admin-guide/ms_ad_tutorial_extend_schema.html)
- [Step 1: Create your LDIF file](https://docs.aws.amazon.com/directoryservice/latest/admin-guide/create.html)
- [Step 2: Import your LDIF file](https://docs.aws.amazon.com/directoryservice/latest/admin-guide/import.html)
- [StartSchemaExtension API reference](https://docs.aws.amazon.com/directoryservice/latest/devguide/API_StartSchemaExtension.html)
- [AWS Security Blog: Extending the schema for application support](https://aws.amazon.com/blogs/security/how-to-add-more-application-support-to-your-microsoft-ad-directory-by-extending-the-schema)
- [Enabling server-side LDAPS](https://docs.aws.amazon.com/directoryservice/latest/admin-guide/ms_ad_ldap_server_side.html)
- [Set up AWS Private CA Connector for AD](https://docs.aws.amazon.com/directoryservice/latest/admin-guide/ms_ad_pca_connector.html)
- [AWS Security Blog: Enabling LDAPS with your own enterprise CA](https://aws.amazon.com/blogs/security/how-to-enable-ldaps-for-your-aws-microsoft-ad-directory)
- [AWS Private CA pricing](https://aws.amazon.com/private-ca/pricing/)

### Google Cloud Managed Service for Microsoft AD

- [About schema extension](https://docs.cloud.google.com/managed-microsoft-ad/docs/schema-extension)
- [Extend schema](https://docs.cloud.google.com/managed-microsoft-ad/docs/extend-schema)
- [`gcloud active-directory domains extend-schema`](https://docs.cloud.google.com/sdk/gcloud/reference/active-directory/domains/extend-schema)
- [Enable LDAPS](https://docs.cloud.google.com/managed-microsoft-ad/docs/how-to-use-ldaps)

### Active Directory schema

- [Class organizationalPerson (MS-ADSC)](https://learn.microsoft.com/en-us/openspecs/windows_protocols/ms-adsc/092b4460-3e6f-4ce4-b548-cf81a6876957)
- [Person class](https://learn.microsoft.com/en-us/windows/win32/adschema/c-person)
- [inetOrgPerson class](https://learn.microsoft.com/en-us/windows/win32/adschema/c-inetorgperson)
- [User class](https://learn.microsoft.com/en-us/windows/win32/adschema/c-user)
- [Class inheritance in the Active Directory schema](https://learn.microsoft.com/en-us/windows/win32/ad/class-inheritance-in-the-active-directory-schema)

## License

directory-service-tf is licensed under the terms of the [BSD 3-Clause License](LICENSE).
