"""Linux AMD64 targets for bootstrapping the isolated CE builder."""

def _home_impl(ctx):
    home = ctx.actions.declare_directory(ctx.label.name + ".jdk")
    driver = ctx.actions.declare_file(ctx.label.name + ".launcher.py")

    # Reuse the source Native Image driver with a relocatable distribution root.
    ctx.actions.expand_template(
        template = ctx.file.template,
        output = driver,
        substitutions = {
            "{SVM_ROOT}": "Path(__file__).resolve().parents[1]",
            "{CC}": repr("/usr/bin/gcc"),
            "{LLVM_CONFIG}": repr(""),
        },
    )
    args = ctx.actions.args()
    args.add_all([home.path, ctx.file.base.path, driver, ctx.file.espresso, ctx.file.suite, ctx.file.version])
    args.add_all(ctx.files.jars)
    ctx.actions.run(
        executable = ctx.executable.pack,
        inputs = [ctx.file.base, driver, ctx.file.espresso, ctx.file.suite, ctx.file.version] + ctx.files.jars,
        arguments = [args],
        outputs = [home],
        mnemonic = "TerminusHome",
    )
    return [DefaultInfo(files = depset([home]))]

terminus_home = rule(
    implementation = _home_impl,
    attrs = {
        "base": attr.label(allow_single_file = True, mandatory = True),
        "template": attr.label(allow_single_file = True, mandatory = True),
        "espresso": attr.label(allow_single_file = True, mandatory = True),
        "suite": attr.label(allow_single_file = True, mandatory = True),
        "version": attr.label(allow_single_file = True, mandatory = True),
        "jars": attr.label_list(mandatory = True),
        "pack": attr.label(executable = True, cfg = "exec", mandatory = True),
    },
)

def _builder_impl(ctx):
    output = ctx.actions.declare_directory(ctx.label.name + ".image")
    provider = [f for f in ctx.files.provider if f.basename == "EspressoExternalVMAccessBuilder.java"]
    if len(provider) != 1:
        fail("Expected exactly one Espresso VMAccess provider")
    args = ctx.actions.args()
    inputs = [ctx.file.home, provider[0]]
    args.add_all([ctx.file.home.path, provider[0], output.path])
    if ctx.file.gc:
        inputs.append(ctx.file.gc)
        args.add(ctx.file.gc)
    ctx.actions.run(
        executable = ctx.executable.bootstrap,
        inputs = inputs,
        outputs = [output],
        arguments = [args],
        mnemonic = "TerminusBootstrap",
        progress_message = "AOT compiling the Terminus CE builder with %s for Ristretto" % ("Shenandoah" if ctx.file.gc else "Serial"),
        execution_requirements = {"no-remote": "1"},
        env = {"PATH": "/usr/bin:/bin"},
    )
    return [DefaultInfo(files = depset([output]))]

terminus_builder = rule(
    implementation = _builder_impl,
    attrs = {
        "bootstrap": attr.label(executable = True, cfg = "exec", mandatory = True),
        "home": attr.label(allow_single_file = True, mandatory = True),
        "gc": attr.label(allow_single_file = True),
        "provider": attr.label(mandatory = True),
    },
)
