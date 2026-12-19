#!/usr/bin/env groovy
/*
 * Generates LDAP schema from config/schema.yaml.
 *
 * Targets:
 *   ad      Active Directory. One LDIF that adds attributeSchema and classSchema
 *           objects under the real schema DN (so --domain is required). The same
 *           file works with ldifde, the AWS Managed Microsoft AD console or
 *           StartSchemaExtension API, and `gcloud active-directory domains
 *           extend-schema`: no comments (the cloud services document none), LF
 *           line endings, and the schema cache refresh in AWS's documented form.
 *   opendj  OpenDJ-family directories (OpenDJ, PingDirectory). A drop-in schema
 *           file in RFC 4512 format (cn=schema with attributeTypes / objectClasses
 *           values), plus dsconfig batch files that create backend indexes, one
 *           for OpenDJ and one for PingDirectory, whose subcommands differ.
 *   all     Both (so --domain is required).
 *
 * Usage:
 *   groovy generator/GenerateSchema.groovy [-t ad|opendj|all] [-d domain] [-p profile] [--only name,...] [-o outDir] [-b backend] [schema.yaml]
 *
 * Defaults: target from the YAML's schemaType, input config/schema.yaml, output
 * build/schema (both relative to the project directory), backend userRoot.
 *
 * Profiles (-p): a named subset of the schema from the YAML's `profiles`, for
 * example a minimal extension for a corporate forest. OIDs are assigned from
 * the full schema first, so a profile's definitions are identical to the full
 * schema's. Output goes to <outDir>/<profile>/<target>/.
 *
 * Additions (--only, AD only): for a directory that already has the schema, an
 * LDIF of just the named attributes and classes (comma-separated; the option may
 * be repeated), written to ad/ci-schema-additions-<UTC timestamp>.ldf, so each
 * run gets its own file. Everything not named is
 * taken to be in the directory already. A class not named that lists a named
 * attribute in its may (or a named class in its possSuperiors) gets a modify that
 * adds it; AD cannot add a required attribute to an existing class, so a named
 * attribute in such a class's must is an error. OpenDJ-family directories take
 * the whole schema file again instead, since their definitions can be replaced.
 *
 * OIDs: every entry has an explicit `oid` key under its section's arc from
 * `oidArcs`, and the numbers never change. An entry without one is an error
 * that names the next free number. (With no oid keys at all, a section is
 * numbered in file order: a provisional mode for a schema not yet deployed.)
 *
 * Output is deterministic (entries are written in OID order, with no
 * timestamps), so regenerating from an unchanged YAML gives identical files.
 * Only the name of an additions file carries a timestamp, not its content.
 */

import groovy.transform.Field
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

@Field static final String ORIGIN = 'Canonical Identity defined'

@Field static final List<String> DEFAULT_POSS_SUPERIORS = ['organizationalUnit', 'container', 'domainDNS']

// BER encoding of 1.3.12.2.1011.28.0.714, the OM object class for DN-syntax (Object(DS-DN)) attributes.
@Field static final byte[] AD_DN_OM_OBJECT_CLASS = [0x2B, 0x0C, 0x02, 0x87, 0x73, 0x1C, 0x00, 0x85, 0x4A] as byte[]

// The tightest limit among the ways the AD file is applied: AWS's StartSchemaExtension
// LdifContent (GCP and the AWS console accept files up to 1 MB).
@Field static final int AD_MAX_CHARS = 500000

@Field static final Map<String, Map> ATTRIBUTE_TYPES = [
    string   : [syntax  : '1.3.6.1.4.1.1466.115.121.1.15', equality: 'caseIgnoreMatch',
                substr  : 'caseIgnoreSubstringsMatch',
                adSyntax: '2.5.5.12', omSyntax: 64],
    boolean  : [syntax  : '1.3.6.1.4.1.1466.115.121.1.7', equality: 'booleanMatch',
                adSyntax: '2.5.5.8', omSyntax: 1],
    timestamp: [syntax  : '1.3.6.1.4.1.1466.115.121.1.24', equality: 'generalizedTimeMatch',
                ordering: 'generalizedTimeOrderingMatch',
                adSyntax: '2.5.5.11', omSyntax: 24],
    dn       : [syntax  : '1.3.6.1.4.1.1466.115.121.1.12', equality: 'distinguishedNameMatch',
                sup     : 'distinguishedName',
                adSyntax: '2.5.5.1', omSyntax: 127, omObjectClass: AD_DN_OM_OBJECT_CLASS],
    integer  : [syntax  : '1.3.6.1.4.1.1466.115.121.1.27', equality: 'integerMatch',
                ordering: 'integerOrderingMatch',
                adSyntax: '2.5.5.9', omSyntax: 2],
    // Octet string: raw bytes, which LDIF tools show base64-encoded. The syntax of
    // draft-good-ldap-changelog's changes attribute.
    binary   : [syntax  : '1.3.6.1.4.1.1466.115.121.1.40', equality: 'octetStringMatch',
                adSyntax: '2.5.5.10', omSyntax: 4],
]

// AD searchFlags bits (MS-ADTS). AD-internal bits (fEXTENDEDLINKTRACKING 0x400,
// fPARTITIONSECRET 0x1000) are deliberately not offered.
@Field static final Map<String, Integer> SEARCH_FLAGS = [
    index           : 0x1,
    containerIndex  : 0x2,
    anr             : 0x4,
    preserveOnDelete: 0x8,
    copy            : 0x10,
    tupleIndex      : 0x20,
    subtreeIndex    : 0x40,
    confidential    : 0x80,
    neverAudit      : 0x100,
    rodcFiltered    : 0x200,
    baseOnly        : 0x800,
]

@Field static final Map<String, Map> CLASS_TYPES = [
    structural: [ldap: 'STRUCTURAL', adCategory: 1],
    abstract  : [ldap: 'ABSTRACT', adCategory: 2],
    aux       : [ldap: 'AUXILIARY', adCategory: 3],
]

// OpenDJ-family index batch files: the products' dsconfig subcommands and batch options differ.
@Field static final Map<String, Map> DSCONFIG = [
    opendj: [product: 'OpenDJ', subcommand: 'create-backend-index', batchOption: '--batchFilePath'],
    ping  : [product: 'PingDirectory', subcommand: 'create-local-db-index', batchOption: '--batch-file'],
]

@Field static final List<String> TARGETS = ['ad', 'opendj']

@Field static final String USAGE = 'usage: groovy generator/GenerateSchema.groovy [-t ad|opendj|all] [-d domain] [-p profile] [--only name,...] [-o outDir] [-b backend] [schema.yaml]'

// ---------------------------------------------------------------------------
// Main
// ---------------------------------------------------------------------------

File projectDir = new File(getClass().protectionDomain.codeSource.location.toURI()).parentFile.parentFile
File input = new File(projectDir, 'config/schema.yaml')
File outDir = new File(projectDir, 'build/schema')
String target = null
String profile = null
String domain = null
String backend = 'userRoot'
List<String> only = []

Iterator<String> argv = (args as List<String>).iterator()
while (argv.hasNext()) {
    String arg = argv.next()
    switch (arg) {
        case ['-t', '--target']:
            target = argv.hasNext() ? argv.next() : fail("$arg needs a value")
            break
        case ['-o', '--out']:
            outDir = new File(argv.hasNext() ? argv.next() : fail("$arg needs a value"))
            break
        case ['-d', '--domain']:
            domain = argv.hasNext() ? argv.next() : fail("$arg needs a value")
            break
        case ['-p', '--profile']:
            profile = argv.hasNext() ? argv.next() : fail("$arg needs a value")
            break
        case '--only':
            only.addAll(names((argv.hasNext() ? argv.next() : fail("$arg needs a value")).tokenize(',')))
            break
        case ['-b', '--backend']:
            backend = argv.hasNext() ? argv.next() : fail("$arg needs a value")
            break
        case ['-h', '--help']:
            println USAGE
            System.exit(0)
        default:
            if (arg.startsWith('-')) fail("unknown option: $arg\n$USAGE")
            input = new File(arg)
    }
}

if (!input.isFile()) fail("schema file not found: $input")

// SnakeYAML (bundled with Groovy) rather than YamlSlurper, which does not resolve
// anchors and aliases; the schema uses them to share lists between classes.
Map doc = input.withReader('UTF-8') { new Yaml(new SafeConstructor(new LoaderOptions())).load(it) } as Map
target = target ?: doc.schemaType?.toString()
if (!target) fail("no target given and no schemaType in $input")
if (target != 'all' && !(target in TARGETS)) fail("unknown target '$target' (expected one of: ${(TARGETS + 'all').join(', ')})")
List<String> targets = target == 'all' ? TARGETS : [target]
if (only && targets != ['ad']) fail("--only is for the AD target (-t ad): OpenDJ-family directories take the whole schema file again")
if ('ad' in targets && !domain) fail("target 'ad' needs the directory's DNS domain, for the schema DN: -d corp.example.com")
if (domain && !(domain ==~ /[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)+/)) fail("invalid domain '$domain' (expected a DNS name such as corp.example.com)")

Map schema = (doc.schema ?: [:]) as Map
Map arcs = (doc.oidArcs ?: [:]) as Map
List<Map> attributes = ((schema.attributeTypes ?: [:]) as Map).collect { name, d -> attributeFrom(name as String, (d ?: [:]) as Map) }
List<Map> classes = ((schema.objectClasses ?: [:]) as Map).collect { name, d -> classFrom(name as String, (d ?: [:]) as Map) }

List<String> errors = []
List<String> notes = []
assignOids('attributeTypes', attributes, text(arcs.attributeTypes), errors, notes)
assignOids('objectClasses', classes, text(arcs.objectClasses), errors, notes)
errors.addAll(validate(attributes, classes))
if (profile) {
    Map profiles = (doc.profiles ?: [:]) as Map
    if (!profiles.containsKey(profile)) {
        errors << "unknown profile '$profile' (defined: ${profiles.keySet().join(', ') ?: 'none'})"
    } else {
        Map p = (profiles[profile] ?: [:]) as Map
        errors.addAll(validateProfile(profile, names(p.attributeTypes), names(p.objectClasses), attributes, classes))
        if (!errors) {
            Set<String> keepAttributes = names(p.attributeTypes)*.toLowerCase() as Set
            Set<String> keepClasses = names(p.objectClasses)*.toLowerCase() as Set
            attributes = attributes.findAll { (it.name as String).toLowerCase() in keepAttributes }
            classes = classes.findAll { (it.name as String).toLowerCase() in keepClasses }
        }
    }
}
List<Map> classChanges = []
if (only && !errors) {
    Map selected = selectAdditions(only, attributes, classes, profile, errors)
    attributes = selected.attributes as List<Map>
    classes = selected.classes as List<Map>
    classChanges = selected.classChanges as List<Map>
}
if (errors) fail("${errors.size()} problem(s) in $input:\n" + errors.collect { "  - $it" }.join('\n'))
notes.each { System.err.println "note: $it" }

attributes.sort(true, byOid)
classes.sort(true, byOid)

String source = relativeTo(projectDir, input) + (profile ? " (profile $profile)" : '')
String prefix = profile ? "$profile/" : ''
targets.each { String t ->
    Map<String, String> files = [:]
    if (t == 'ad') {
        String ldif = renderAd(attributes, classes, classChanges, domain)
        if (ldif.length() > AD_MAX_CHARS) fail("the AD LDIF is ${ldif.length()} characters; AWS's StartSchemaExtension accepts at most $AD_MAX_CHARS")
        String name = only ? "ci-schema-additions-${new Date().format("yyyyMMdd'T'HHmmss'Z'", TimeZone.getTimeZone('UTC'))}" : 'ci-schema'
        files["${prefix}ad/${name}.ldf".toString()] = ldif
    } else {
        files["${prefix}opendj/99-ci-schema.ldif".toString()] = renderLdapSchema(attributes, classes, source)
        DSCONFIG.keySet().each { String product ->
            files["${prefix}opendj/ci-indexes-${product}.dsconfig".toString()] = renderIndexes(attributes, source, product, backend)
        }
    }
    files.each { String path, String content ->
        File out = new File(outDir, path)
        out.parentFile.mkdirs()
        out.setText(content, 'UTF-8')
        println "wrote ${relativeTo(projectDir, out)}"
    }
}
println "${attributes.size()} attributeTypes (${attributes.count { it.searchFlags }} with searchFlags), ${classes.size()} objectClasses"
classChanges.each { Map ch ->
    println "modifies ${ch.name}: " + ([may: 'mayContain', possSuperiors: 'possSuperiors'].findResults { k, v -> ch[k] ? "adds $v ${(ch[k] as List).join(', ')}" : null }.join('; '))
}

// ---------------------------------------------------------------------------
// Model
// ---------------------------------------------------------------------------

static Map attributeFrom(String name, Map d) {
    [name       : name,
     oid        : text(d.oid),
     type       : text(d.type),
     singleValue: d.singleValue,
     description: text(d.description),
     searchFlags: names(d.searchFlags)]
}

static Map classFrom(String name, Map d) {
    Map<String, List<String>> must = perTarget(d.must)
    Map<String, List<String>> mayListed = perTarget(d.may)
    [name         : name,
     oid          : text(d.oid),
     type         : d.type instanceof Map ? (d.type as Map).collectEntries { k, v -> [k as String, text(v)] } : text(d.type),
     description  : text(d.description),
     sup          : d.sup instanceof Map ? (d.sup as Map).collectEntries { k, v -> [k as String, text(v)] } : (text(d.sup) ?: 'top'),
     must         : must,
     mayListed    : mayListed,
     // must wins: an attribute required by the class is dropped from its may list,
     // so classes can share one may list and each require a different member of it.
     may          : TARGETS.collectEntries { String t ->
         Set<String> required = must[t]*.toLowerCase() as Set
         [t, mayListed[t].findAll { !required.contains(it.toLowerCase()) }]
     },
     badListKeys  : [must: badKeys(d.must), may: badKeys(d.may)],
     possSuperiors: names(d.possSuperiors) ?: DEFAULT_POSS_SUPERIORS,
     rdnAttribute : text(d.rdnAttribute)]
}

/** A class's type for a target: `type` is either one type or a map of target to type. */
static String typeFor(Map c, String target) {
    c.type instanceof Map ? (c.type as Map)[target] : c.type
}

/**
 * must/may for each target. A plain list applies to every target; a map takes
 * `all` (every target) plus per-target lists, because the directories' standard
 * classes inherit, and even define, different attributes.
 */
static Map<String, List<String>> perTarget(Object v) {
    Map m = v instanceof Map ? v as Map : [all: v]
    List<String> common = names(m.all)
    TARGETS.collectEntries { String t -> [t, (common + names(m[t])) as List<String>] }
}

/** Keys of a must/may map that are neither `all` nor a target. */
static Set<String> badKeys(Object v) {
    v instanceof Map ? ((v as Map).keySet().collect { it.toString() } as Set) - (['all'] + TARGETS) : [] as Set
}

/** A trimmed string, or null when the value is missing or blank. */
static String text(Object v) {
    String s = v?.toString()?.trim()
    s ? s : null
}

/**
 * A list of names, dropping the null entries a bare "- " in YAML produces. Nested
 * lists are flattened, so a list can combine shared sets: [*ciAttributes, *personAttributes].
 */
static List<String> names(Object v) {
    List raw = v instanceof List ? (v as List).flatten() : (v == null ? [] : [v])
    raw.collect { text(it) }.findAll() as List<String>
}

/** A class's superclass for a target: `sup` is either one name or a map of target to name. */
static String supFor(Map c, String target) {
    c.sup instanceof Map ? (c.sup as Map)[target] : c.sup
}

/** The AD searchFlags bitmask for an attribute's flags. */
static int searchFlagsValue(Map a) {
    a.searchFlags.sum(0) { SEARCH_FLAGS[it] ?: 0 } as int
}

/** OpenDJ-family backend index types for an attribute, or an empty list for none. */
static List<String> indexTypes(Map a) {
    List<String> types = []
    if ('index' in a.searchFlags) {
        types << 'equality' << 'presence'
        if (ATTRIBUTE_TYPES[a.type]?.ordering) types << 'ordering'
    }
    if ('tupleIndex' in a.searchFlags) types << 'substring'
    types
}

// ---------------------------------------------------------------------------
// Additions (--only)
// ---------------------------------------------------------------------------

/**
 * The named attributes and classes, plus the changes the classes not named need:
 * [attributes, classes, classChanges], where each class change is
 * [name, may: [...], possSuperiors: [...]]. Problems are added to errors.
 */
static Map selectAdditions(List<String> only, List<Map> attributes, List<Map> classes, String profile, List<String> errors) {
    Set<String> wanted = only*.toLowerCase() as Set
    Closure<Boolean> picked = { Map e -> (e.name as String).toLowerCase() in wanted }
    Set<String> known = (attributes + classes).collect { (it.name as String).toLowerCase() } as Set
    only.findAll { !(it.toLowerCase() in known) }.each {
        errors << "--only: no attribute or class named $it${profile ? " in profile $profile" : ''}".toString()
    }
    List<Map> newAttributes = attributes.findAll(picked)
    List<Map> newClasses = classes.findAll(picked)
    Set<String> newAttributeNames = newAttributes.collect { (it.name as String).toLowerCase() } as Set
    Set<String> newClassNames = newClasses.collect { (it.name as String).toLowerCase() } as Set
    List<Map> classChanges = []
    (classes - newClasses).each { Map c ->
        c.must.ad.findAll { it.toLowerCase() in newAttributeNames }.each {
            errors << "--only: ${c.name} requires $it, and AD cannot add a required attribute to a class it already has (name ${c.name} too if it is new)".toString()
        }
        List<String> may = c.may.ad.findAll { it.toLowerCase() in newAttributeNames }
        List<String> sups = typeFor(c, 'ad') == 'structural' ? ownPossSuperiors(c).findAll { it.toLowerCase() in newClassNames } : []
        if (may || sups) classChanges << [name: c.name, may: may, possSuperiors: sups]
    }
    [attributes: newAttributes, classes: newClasses, classChanges: classChanges]
}

// ---------------------------------------------------------------------------
// OIDs and validation
// ---------------------------------------------------------------------------

static void assignOids(String section, List<Map> entries, String arc, List<String> errors, List<String> notes) {
    List<Map> missing = entries.findAll { !it.oid }
    if (arc) entries.findAll { it.oid && !(it.oid as String).startsWith("$arc.") }.each { Map e ->
        errors << "$section: ${e.name} has oid ${e.oid}, which is not under oidArcs.$section ($arc)".toString()
    }
    if (!missing) return
    if (missing.size() != entries.size()) {
        int next = 1 + ((entries*.oid.findAll { it && arc && (it as String).startsWith("$arc.") }
                .collect { ((it as String) - "$arc.") }.findAll { it ==~ /\d+/ }*.toInteger().max()) ?: 0)
        missing.eachWithIndex { Map e, int i ->
            errors << "$section: ${e.name} has no oid; the next free one is $arc.${next + i}".toString()
        }
        return
    }
    if (!arc || !(arc ==~ /\d+(\.\d+)+/)) {
        errors << "$section: entries have no oid, so oidArcs.$section must be set to a valid OID arc"
        return
    }
    entries.eachWithIndex { Map e, int i -> e.oid = "$arc.${i + 1}".toString() }
    notes << "$section: no oid keys, so OIDs are provisional ($arc.1-${entries.size()}, in file order)"
}

static List<String> validate(List<Map> attributes, List<Map> classes) {
    List<String> errors = []
    Map<String, String> seenNames = [:]
    Map<String, String> seenOids = [:]

    Closure common = { String kind, Map e ->
        String label = "$kind ${e.name}"
        if (!(e.name ==~ /[A-Za-z][A-Za-z0-9-]*/)) {
            errors << "$label: name must start with a letter and contain only letters, digits and hyphens"
        }
        String prior = seenNames.put(e.name.toLowerCase(), label)
        if (prior) {
            errors << "$label: name collides with $prior (names are case-insensitive, and AD requires lDAPDisplayName to be unique across attributes and classes)"
        }
        if (!e.oid) return // reported by assignOids
        if (!(e.oid ==~ /\d+(\.\d+)+/)) {
            errors << "$label: invalid oid '${e.oid}'"
        } else {
            prior = seenOids.put(e.oid, label)
            if (prior) errors << "$label: oid ${e.oid} is already used by $prior"
        }
    }

    attributes.each { Map a ->
        String label = "attributeType ${a.name}"
        common('attributeType', a)
        if (!ATTRIBUTE_TYPES[a.type]) {
            errors << "$label: unknown type '${a.type}' (expected one of: ${ATTRIBUTE_TYPES.keySet().join(', ')})"
        }
        if (!(a.singleValue instanceof Boolean)) {
            errors << "$label: singleValue must be true or false"
        }
        a.searchFlags.findAll { !SEARCH_FLAGS.containsKey(it) }.each {
            errors << "$label: unknown searchFlag '$it' (expected one of: ${SEARCH_FLAGS.keySet().join(', ')})"
        }
        a.searchFlags.countBy { it }.findAll { k, n -> n > 1 }.each { k, n ->
            errors << "$label: searchFlag '$k' is listed more than once"
        }
        if ('anr' in a.searchFlags) {
            if (!('index' in a.searchFlags)) errors << "$label: searchFlag 'anr' requires 'index'"
            if (a.type != 'string') errors << "$label: searchFlag 'anr' requires type string"
        }
        if ('tupleIndex' in a.searchFlags && a.type != 'string') {
            errors << "$label: searchFlag 'tupleIndex' requires type string"
        }
    }

    Set<String> defined = attributes.collect { (it.name as String).toLowerCase() } as Set
    Set<String> definedClasses = classes.collect { (it.name as String).toLowerCase() } as Set
    classes.each { Map c ->
        common('objectClass', c)
        if (c.type instanceof Map) {
            Map type = c.type as Map
            (type.keySet() - TARGETS).each { errors << "objectClass ${c.name}: type has unknown target '$it' (expected: ${TARGETS.join(', ')})" }
        }
        TARGETS.each { String t ->
            String type = typeFor(c, t)
            if (!CLASS_TYPES[type]) {
                errors << "objectClass ${c.name}: unknown type '${type}'${c.type instanceof Map ? " for $t" : ''} (expected one of: ${CLASS_TYPES.keySet().join(', ')})"
            }
        }
        if (c.sup instanceof Map) {
            Map sup = c.sup as Map
            (sup.keySet() - TARGETS).each { errors << "objectClass ${c.name}: sup has unknown target '$it' (expected: ${TARGETS.join(', ')})" }
            TARGETS.findAll { !sup[it] }.each { errors << "objectClass ${c.name}: sup has no class for target '$it'" }
        }
        TARGETS.collect { supFor(c, it) }.findAll().unique().each { String s ->
            if (s.toLowerCase().startsWith('ci') && !definedClasses.contains(s.toLowerCase())) {
                errors << "objectClass ${c.name}: sup references undefined class $s"
            }
        }
        c.badListKeys.each { String list, Set<String> keys ->
            keys.each { errors << "objectClass ${c.name}: $list has unknown key '$it' (expected: all, ${TARGETS.join(', ')})" }
        }
        // An attribute in both must and may is fine (must wins); a repeat within either list is not.
        TARGETS.each { String t ->
            [must: c.must[t], may: c.mayListed[t]].each { String list, List<String> listed ->
                listed.groupBy { it.toLowerCase() }.findAll { k, v -> v.size() > 1 }.each { k, v ->
                    errors << "objectClass ${c.name}: ${v[0]} is listed more than once in $list for $t"
                }
            }
        }
        // AD fixes each structural class's naming attribute (rDNAttID): it must be
        // required by the class, and one of ours must be a single-valued string.
        if (c.rdnAttribute) {
            String rdn = c.rdnAttribute
            if (typeFor(c, 'ad') != 'structural') {
                errors << "objectClass ${c.name}: rdnAttribute only applies to a class that is structural in AD"
            }
            if (!c.must.ad*.toLowerCase().contains(rdn.toLowerCase())) {
                errors << "objectClass ${c.name}: rdnAttribute $rdn must be in the class's must list"
            }
            Map a = attributes.find { (it.name as String).equalsIgnoreCase(rdn) } as Map
            if (a && (a.type != 'string' || !a.singleValue)) {
                errors << "objectClass ${c.name}: rdnAttribute $rdn must be a single-valued string"
            }
        }
        // possSuperiors may name our own classes; those must exist and be structural in AD.
        c.possSuperiors.findAll { it.toLowerCase().startsWith('ci') }.each { String p ->
            Map pc = classes.find { (it.name as String).equalsIgnoreCase(p) } as Map
            if (!pc) {
                errors << "objectClass ${c.name}: possSuperiors references undefined class $p"
            } else if (typeFor(pc, 'ad') != 'structural') {
                errors << "objectClass ${c.name}: possSuperiors class $p must be structural in AD"
            }
        }
        if (c.possSuperiors != DEFAULT_POSS_SUPERIORS && typeFor(c, 'ad') != 'structural') {
            errors << "objectClass ${c.name}: possSuperiors only applies to a class that is structural in AD"
        }
        // Only our own (ci-prefixed) attributes can be checked; others are assumed to be standard schema.
        TARGETS.collectMany { c.must[it] + c.may[it] }.unique { it.toLowerCase() }
            .findAll { it.toLowerCase().startsWith('ci') && !defined.contains(it.toLowerCase()) }
            .each { errors << "objectClass ${c.name}: references undefined attribute $it" }
    }
    errors
}

/** Checks a profile's entries exist and that it is self-contained for our own (ci-prefixed) names. */
static List<String> validateProfile(String profile, List<String> attributeNames, List<String> classNames, List<Map> attributes, List<Map> classes) {
    List<String> errors = []
    String label = "profile $profile"
    if (!attributeNames && !classNames) errors << "$label: lists no attributeTypes or objectClasses"
    Map<String, Map> attributesByName = attributes.collectEntries { [(it.name as String).toLowerCase(), it] }
    Map<String, Map> classesByName = classes.collectEntries { [(it.name as String).toLowerCase(), it] }
    attributeNames.findAll { !attributesByName.containsKey(it.toLowerCase()) }.each { errors << "$label: unknown attributeType $it" }
    classNames.findAll { !classesByName.containsKey(it.toLowerCase()) }.each { errors << "$label: unknown objectClass $it" }

    Set<String> included = (attributeNames + classNames)*.toLowerCase() as Set
    classNames.collect { classesByName[it.toLowerCase()] }.findAll().each { Map c ->
        List<String> refs = TARGETS.collectMany { c.must[it] + c.may[it] } + TARGETS.collect { supFor(c, it) }.findAll()
        refs.unique().findAll { it.toLowerCase().startsWith('ci') && !included.contains(it.toLowerCase()) }.each {
            errors << "$label: objectClass ${c.name} needs $it, which the profile does not include"
        }
    }
    errors
}

@Field static final Comparator<Map> byOid = { Map a, Map b ->
    List<BigInteger> x = a.oid.tokenize('.').collect { it as BigInteger }
    List<BigInteger> y = b.oid.tokenize('.').collect { it as BigInteger }
    for (int i = 0; i < Math.min(x.size(), y.size()); i++) {
        int c = x[i] <=> y[i]
        if (c) return c
    }
    x.size() <=> y.size()
} as Comparator<Map>

// ---------------------------------------------------------------------------
// OpenDJ family (OpenDJ, PingDirectory)
// ---------------------------------------------------------------------------

static String renderLdapSchema(List<Map> attributes, List<Map> classes, String source) {
    List<String> lines = [
        "# Generated by generator/GenerateSchema.groovy from $source. Do not edit by hand.",
        '#',
        "# Install by copying into the server's schema directory (db/schema/ on OpenDJ,",
        '# config/schema/ on PingDirectory) and restarting, or apply the values online',
        '# with ldapmodify against cn=schema. Then run the index batch file for your',
        '# product (ci-indexes-opendj.dsconfig or ci-indexes-ping.dsconfig).',
        'dn: cn=schema',
        'objectClass: top',
        'objectClass: ldapSubentry',
        'objectClass: subschema',
        'cn: schema',
    ]
    attributes.each { lines << ldifLine('attributeTypes', attributeDefinition(it)) }
    classes.each { lines << ldifLine('objectClasses', classDefinition(it)) }
    lines.join('\n') + '\n'
}

static String attributeDefinition(Map a) {
    Map t = ATTRIBUTE_TYPES[a.type]
    List<String> parts = ['(', a.oid, "NAME '${a.name}'"]
    if (a.description) parts << "DESC '${qdstring(a.description)}'"
    if (t.sup) parts << "SUP ${t.sup}"
    parts << "EQUALITY ${t.equality}"
    if (t.ordering) parts << "ORDERING ${t.ordering}"
    if (t.substr) parts << "SUBSTR ${t.substr}"
    parts << "SYNTAX ${t.syntax}"
    if (a.singleValue) parts << 'SINGLE-VALUE'
    parts << "X-ORIGIN '${qdstring(ORIGIN)}'" << ')'
    parts.join(' ')
}

static String classDefinition(Map c) {
    List<String> parts = ['(', c.oid, "NAME '${c.name}'"]
    if (c.description) parts << "DESC '${qdstring(c.description)}'"
    parts << "SUP ${supFor(c, 'opendj')}" << CLASS_TYPES[typeFor(c, 'opendj')].ldap
    if (c.must.opendj) parts << "MUST ${oids(c.must.opendj)}"
    if (c.may.opendj) parts << "MAY ${oids(c.may.opendj)}"
    parts << "X-ORIGIN '${qdstring(ORIGIN)}'" << ')'
    parts.join(' ')
}

/** RFC 4512 oids: a single name, or a parenthesized $-separated list. */
static String oids(List<String> names) {
    names.size() == 1 ? names[0] : '( ' + names.join(' $ ') + ' )'
}

/** RFC 4512 qdstring escaping: backslash and single quote. */
static String qdstring(String s) {
    s.replace('\\', '\\5C').replace("'", '\\27')
}

/** A dsconfig batch file creating a backend index for each attribute flagged index/tupleIndex. */
static String renderIndexes(List<Map> attributes, String source, String product, String backend) {
    Map d = DSCONFIG[product]
    List<String> lines = [
        "# Generated by generator/GenerateSchema.groovy from $source. Do not edit by hand.",
        '#',
        "# ${d.product}: creates backend indexes in the $backend backend for attributes",
        '# whose searchFlags include index (equality, presence, and ordering for',
        '# timestamp/integer) or tupleIndex (substring). Run after the schema is',
        '# installed:',
        "#   dsconfig ${d.batchOption} ci-indexes-${product}.dsconfig --no-prompt <connection options>",
        '# If the backend already holds entries, rebuild the new indexes afterwards',
        '# with rebuild-index.',
        '',
    ]
    List<Map> indexed = attributes.findAll { indexTypes(it) }
    if (!indexed) lines << '# No attributes have index or tupleIndex in searchFlags.'
    indexed.each { Map a ->
        String sets = indexTypes(a).collect { "--set index-type:$it" }.join(' ')
        lines << "${d.subcommand} --backend-name $backend --index-name ${a.name} $sets".toString()
    }
    lines.join('\n') + '\n'
}

// ---------------------------------------------------------------------------
// Active Directory
// ---------------------------------------------------------------------------

/**
 * One LDIF for every way AD schema is applied: ldifde, AWS Managed Microsoft AD and
 * GCP Managed Microsoft AD. The cloud services require the real schema DN and
 * document no comment support, so the file has no comments; ldifde needs no -c
 * substitution. LF line endings are valid LDIF (RFC 2849) and are what AWS's
 * LdifContent uses; the services apply the file with ldifde themselves.
 */
static String renderAd(List<Map> attributes, List<Map> classes, List<Map> classChanges, String domain) {
    String schemaDn = 'CN=Schema,CN=Configuration,' + domain.tokenize('.').collect { "DC=$it" }.join(',')
    List<String> lines = []

    attributes.each { Map a ->
        Map t = ATTRIBUTE_TYPES[a.type]
        List<List> entry = [
            ['dn', "CN=${a.name},$schemaDn"],
            ['changetype', 'add'],
            ['objectClass', 'top'],
            ['objectClass', 'attributeSchema'],
            ['cn', a.name],
            ['attributeID', a.oid],
            ['lDAPDisplayName', a.name],
            ['adminDisplayName', a.name],
        ]
        if (a.description) entry << ['adminDescription', a.description]
        entry << ['attributeSyntax', t.adSyntax] << ['oMSyntax', t.omSyntax]
        if (t.omObjectClass) entry << ['oMObjectClass', t.omObjectClass]
        entry << ['isSingleValued', a.singleValue ? 'TRUE' : 'FALSE'] << ['searchFlags', searchFlagsValue(a)]
        lines.addAll(entry.collect { ldifLine(it[0] as String, it[1]) })
        lines << ''
    }

    // Classes can only reference the new attributes once the schema cache has reloaded.
    if (attributes) lines.addAll(schemaUpdateNow())

    classes.each { Map c ->
        String dn = "CN=${c.name},$schemaDn"
        List<List> entry = [
            ['dn', dn],
            ['changetype', 'add'],
            ['objectClass', 'top'],
            ['objectClass', 'classSchema'],
            ['cn', c.name],
            ['governsID', c.oid],
            ['lDAPDisplayName', c.name],
            ['adminDisplayName', c.name],
        ]
        if (c.description) entry << ['adminDescription', c.description]
        entry << ['objectClassCategory', CLASS_TYPES[typeFor(c, 'ad')].adCategory] << ['subClassOf', supFor(c, 'ad')]
        if (c.rdnAttribute) entry << ['rDNAttID', c.rdnAttribute]
        c.must.ad.each { entry << ['mustContain', it] }
        c.may.ad.each { entry << ['mayContain', it] }
        if (typeFor(c, 'ad') == 'structural') standardPossSuperiors(c).each { entry << ['possSuperiors', it] }
        entry << ['defaultObjectCategory', dn]
        lines.addAll(entry.collect { ldifLine(it[0] as String, it[1]) })
        lines << ''
    }

    if (classes) lines.addAll(schemaUpdateNow())

    // A class can only be named in possSuperiors once it is in the schema cache,
    // so references to our own classes are added after the reload. Classes the
    // directory already has get their new attributes and superiors here too
    // (--only). Then the cache reloads again.
    List<Map> changes = classes.findAll { typeFor(it, 'ad') == 'structural' && ownPossSuperiors(it) }
            .collect { [name: it.name, may: [], possSuperiors: ownPossSuperiors(it)] } + classChanges
    changes.each { Map ch ->
        lines << ldifLine('dn', "CN=${ch.name},$schemaDn") << 'changetype: modify'
        [may: 'mayContain', possSuperiors: 'possSuperiors'].each { String key, String attr ->
            if (!ch[key]) return
            lines << "add: $attr".toString()
            (ch[key] as List).each { lines << ldifLine(attr, it) }
            lines << '-'
        }
        lines << ''
    }
    if (changes) lines.addAll(schemaUpdateNow())
    lines.join('\n')
}

/** possSuperiors that name our own (ci-prefixed) classes, added to AD only after a schema reload. */
static List<String> ownPossSuperiors(Map c) {
    c.possSuperiors.findAll { it.toLowerCase().startsWith('ci') }
}

/** possSuperiors that name classes AD already has, set when the class is added. */
static List<String> standardPossSuperiors(Map c) {
    c.possSuperiors.findAll { !it.toLowerCase().startsWith('ci') }
}

/**
 * Reloads the schema cache; the empty DN is the rootDSE. Written as in AWS's
 * StartSchemaExtension example ("replace"); ldifde accepts it as well.
 */
static List<String> schemaUpdateNow() {
    ['dn:', 'changetype: modify', 'replace: schemaUpdateNow', 'schemaUpdateNow: 1', '-', '']
}

// ---------------------------------------------------------------------------
// LDIF helpers
// ---------------------------------------------------------------------------

/** One LDIF attribute line, base64-encoding values that are not RFC 2849 SAFE-STRINGs. */
static String ldifLine(String name, Object value) {
    if (value instanceof byte[]) return "$name:: ${value.encodeBase64()}"
    String s = value.toString()
    boolean safe = !s || (!(s[0] in [' ', ':', '<']) && !s.endsWith(' ') && s.every { (it as char) in (char) 1..(char) 127 && !(it in ['\n', '\r']) })
    safe ? "$name: $s" : "$name:: ${s.getBytes('UTF-8').encodeBase64()}"
}

static String relativeTo(File base, File f) {
    String b = base.canonicalPath + File.separator
    String p = f.canonicalPath
    p.startsWith(b) ? p.substring(b.length()) : p
}

static Object fail(String message) {
    System.err.println "error: $message"
    System.exit(1)
}
