# Changelog

## [0.6.0](https://github.com/albertocavalcante/gvy/compare/v0.5.5...v0.6.0) (2026-12-21)


### ⚠ BREAKING CHANGES

* **build:** ~/.mavenrc is no longer read, version-manager shims that are not Maven homes are not used, and a BSP connection whose program is a batch file is refused.
* **build:** BSP connection files (.bsp/*.json) are no longer used automatically. Start the server with `gls --enable-bsp`, or set `groovy.bsp.enabled` to true in VS Code user settings.

### Features

* **build:** fall back to MAVEN_HOME and M2_HOME ([#2636](https://github.com/albertocavalcante/gvy/issues/2636)) ([a805fa1](https://github.com/albertocavalcante/gvy/commit/a805fa1197a493e74eb5aa159b36b15d2edd2e53))
* **build:** start each Maven line as its script does ([#2635](https://github.com/albertocavalcante/gvy/issues/2635)) ([d8cb740](https://github.com/albertocavalcante/gvy/commit/d8cb740dc83d73edc1dd3051fa74cf7684b6500e))
* **ci:** add pure CI fact parsers and record schema ([#2638](https://github.com/albertocavalcante/gvy/issues/2638)) ([3780272](https://github.com/albertocavalcante/gvy/commit/378027262b918bfeb53d7b868c3b75bdf56d43c7))
* **ci:** attribute artifact facts to the producing job ([#2818](https://github.com/albertocavalcante/gvy/issues/2818)) ([a3cda4b](https://github.com/albertocavalcante/gvy/commit/a3cda4bd2b12363266fa778e7a917b505bc905e9))
* **ci:** collect CI facts from GitHub runs and artifacts ([#2640](https://github.com/albertocavalcante/gvy/issues/2640)) ([e3ee4b1](https://github.com/albertocavalcante/gvy/commit/e3ee4b18f4f131f5edb095b92116c66613ff18b0))
* **ci:** collect incrementally into a daily fact store ([#2824](https://github.com/albertocavalcante/gvy/issues/2824)) ([a8966a2](https://github.com/albertocavalcante/gvy/commit/a8966a2a07ead3998a812022f4d3c0666b2c8e02))
* **ci:** rank CI failures from collected facts ([#2813](https://github.com/albertocavalcante/gvy/issues/2813)) ([1923ff4](https://github.com/albertocavalcante/gvy/commit/1923ff441902fcbaadbb9151129a5a79b1a74694))
* **ci:** rank first failures without aggregate gate jobs ([#2823](https://github.com/albertocavalcante/gvy/issues/2823)) ([4977eb9](https://github.com/albertocavalcante/gvy/commit/4977eb9310c0f3a714a18e077384196a98b812c4))
* **ci:** read CI artifacts in memory with hard limits ([#2639](https://github.com/albertocavalcante/gvy/issues/2639)) ([8b79036](https://github.com/albertocavalcante/gvy/commit/8b790368fc4c290ffbf69a1f2f79382aa79250f0))
* **ci:** record how long each job waited for a runner ([#2819](https://github.com/albertocavalcante/gvy/issues/2819)) ([353d042](https://github.com/albertocavalcante/gvy/commit/353d04215e7e877e783586920770208df4817403))
* **codenarc:** link diagnostics to their rule documentation ([#2775](https://github.com/albertocavalcante/gvy/issues/2775)) ([230c3a3](https://github.com/albertocavalcante/gvy/commit/230c3a33692142e1e947e47e69c6a357795e4263)), closes [#2750](https://github.com/albertocavalcante/gvy/issues/2750)
* **e2e:** add a claude-code client profile ([#2808](https://github.com/albertocavalcante/gvy/issues/2808)) ([0a40e52](https://github.com/albertocavalcante/gvy/commit/0a40e527049d97196a2b927b5fa74ba2a5776800))
* **e2e:** change files on disk mid-scenario ([#2765](https://github.com/albertocavalcante/gvy/issues/2765)) ([6923202](https://github.com/albertocavalcante/gvy/commit/6923202b84629632fdea6195e610be0339004d18))
* **e2e:** close the server's stdin and await its exit ([#2781](https://github.com/albertocavalcante/gvy/issues/2781)) ([ccfc2f9](https://github.com/albertocavalcante/gvy/commit/ccfc2f97e87e5358310702d1cb82137e8da8c7bb))
* **e2e:** declare client capabilities on initialize ([#2752](https://github.com/albertocavalcante/gvy/issues/2752)) ([3c2debd](https://github.com/albertocavalcante/gvy/commit/3c2debdcfd8f9ddd925f78e368f9ba130af2cad8))
* **e2e:** script the client's replies to server requests ([#2772](https://github.com/albertocavalcante/gvy/issues/2772)) ([55c2dad](https://github.com/albertocavalcante/gvy/commit/55c2dad701640e49afa417d76125d31765a63d6d))
* **gls:** take the trust decision from the client ([#2634](https://github.com/albertocavalcante/gvy/issues/2634)) ([0ac5296](https://github.com/albertocavalcante/gvy/commit/0ac52960d43624e6a8a60386e0f770a4ac7001ca))
* **jenkins:** compile Jenkins files with default imports ([#2754](https://github.com/albertocavalcante/gvy/issues/2754)) ([413253e](https://github.com/albertocavalcante/gvy/commit/413253edafb9c48ec3fd29a01a44f408bfb1d401)), closes [#2721](https://github.com/albertocavalcante/gvy/issues/2721)
* **quality:** add a scenario scorecard for the e2e tree ([#2742](https://github.com/albertocavalcante/gvy/issues/2742)) ([ea99887](https://github.com/albertocavalcante/gvy/commit/ea99887a0ae32c9f45685d581be212db53c6f095))
* **quality:** compare two scenario scorecards ([#2746](https://github.com/albertocavalcante/gvy/issues/2746)) ([2d5ae94](https://github.com/albertocavalcante/gvy/commit/2d5ae94d1d056512a842e10aba0e7487ca338b07))
* **vscode:** give gvy a listing icon and README artwork ([#2745](https://github.com/albertocavalcante/gvy/issues/2745)) ([2587f9e](https://github.com/albertocavalcante/gvy/commit/2587f9e14ae569039dc9863909a22b98ddc79828))


### Bug Fixes

* **bsp:** report conventional Maven Groovy source roots ([#3008](https://github.com/albertocavalcante/gvy/issues/3008)) ([43e1067](https://github.com/albertocavalcante/gvy/commit/43e106754c9da9122e2094d8fe5992db5caa8924))
* **bsp:** return complete cached classpath snapshots ([#3053](https://github.com/albertocavalcante/gvy/issues/3053)) ([bd48171](https://github.com/albertocavalcante/gvy/commit/bd481710f2c19b9a88699c07c125a1b26efa8132))
* **build-tool:** isolate Gradle connection pool tests ([#2962](https://github.com/albertocavalcante/gvy/issues/2962)) ([2d603c5](https://github.com/albertocavalcante/gvy/commit/2d603c51f3dc06be228f046d104a82cdfb53ea81))
* **build:** create ~/.groovy-lsp owner-only for init scripts ([#2621](https://github.com/albertocavalcante/gvy/issues/2621)) ([fe75b6f](https://github.com/albertocavalcante/gvy/commit/fe75b6f550df8586850465a0e035ea3ef356e716))
* **build:** make the Build Server Protocol opt-in ([#2626](https://github.com/albertocavalcante/gvy/issues/2626)) ([460b3d3](https://github.com/albertocavalcante/gvy/commit/460b3d373cd7b474e3d7d7409aeff7ca46064084))
* **build:** never start a batch file from the server ([#2633](https://github.com/albertocavalcante/gvy/issues/2633)) ([b6d49ba](https://github.com/albertocavalcante/gvy/commit/b6d49ba1db228ba13bd5ba6e97b24a18b6ea65c6))
* **build:** run the current staged server artifact ([#3066](https://github.com/albertocavalcante/gvy/issues/3066)) ([6a0cf37](https://github.com/albertocavalcante/gvy/commit/6a0cf37dc925969c243848c099461addf70201e2))
* **callhierarchy:** prepare a class at its declaration ([#2678](https://github.com/albertocavalcante/gvy/issues/2678)) ([32c4d73](https://github.com/albertocavalcante/gvy/commit/32c4d732e07362a5bf7dc775dd6cb9c7a5456784))
* **callhierarchy:** prepare nothing off a declaration name ([#2672](https://github.com/albertocavalcante/gvy/issues/2672)) ([83323ed](https://github.com/albertocavalcante/gvy/commit/83323eded6b250f2ff23e896f3b274733e07cdc5))
* **ci:** count cancelled runs apart from failed runs ([#2825](https://github.com/albertocavalcante/gvy/issues/2825)) ([a445284](https://github.com/albertocavalcante/gvy/commit/a44528415063413c39318c8f2c696481b1da3ea6))
* **ci:** identify ambiguous Gradle daemons ([#2937](https://github.com/albertocavalcante/gvy/issues/2937)) ([212bfb7](https://github.com/albertocavalcante/gvy/commit/212bfb7bd15273b8896bb53161ed1d9efc6fc6a4))
* **ci:** match detekt test source excludes as globs ([#2936](https://github.com/albertocavalcante/gvy/issues/2936)) ([740c219](https://github.com/albertocavalcante/gvy/commit/740c219b3d54279204204d25d22c2fa75850ff36))
* **ci:** mirror Maven CLI dependency downloads ([#3037](https://github.com/albertocavalcante/gvy/issues/3037)) ([900103a](https://github.com/albertocavalcante/gvy/commit/900103aff8e9765346855e7ba8456ca225b9bf34))
* **ci:** reject numbers beyond float range instead of raising ([#2820](https://github.com/albertocavalcante/gvy/issues/2820)) ([e27ba34](https://github.com/albertocavalcante/gvy/commit/e27ba3455d2f8006e1d4b00c29a74e115c9b7c8a))
* **ci:** relocate partial fact records on retry ([#2930](https://github.com/albertocavalcante/gvy/issues/2930)) ([4d394d5](https://github.com/albertocavalcante/gvy/commit/4d394d54459e7630559e1835d401009ceafed01e))
* **ci:** restore native benchmark setup and source verification ([#2784](https://github.com/albertocavalcante/gvy/issues/2784)) ([887f910](https://github.com/albertocavalcante/gvy/commit/887f910c926a7c58d17954bba0d4707ee9dfeeba))
* **ci:** stop uploading tfplan artifacts and check TFC curl ([#2866](https://github.com/albertocavalcante/gvy/issues/2866)) ([7f5d284](https://github.com/albertocavalcante/gvy/commit/7f5d284fec7d247c4eee60f23b1c3bdd5fec4c78))
* **cli:** route Logback startup warnings to stderr ([#3012](https://github.com/albertocavalcante/gvy/issues/3012)) ([1f3c3ed](https://github.com/albertocavalcante/gvy/commit/1f3c3ed08804a7ddf132533a70fd89d007b75e74))
* **codeaction:** include the base source directory ([#3077](https://github.com/albertocavalcante/gvy/issues/3077)) ([f0e1c5a](https://github.com/albertocavalcante/gvy/commit/f0e1c5af4e43f9c1d5fad3aadf7ce96d84f1382c))
* **codeaction:** respect aliased base spec buffers ([#2983](https://github.com/albertocavalcante/gvy/issues/2983)) ([319f77b](https://github.com/albertocavalcante/gvy/commit/319f77b81ea545ffd941f7fad3490582651d1215))
* **code:** discover Groovy projects when GDSL opens first ([#2800](https://github.com/albertocavalcante/gvy/issues/2800)) ([3bc8aef](https://github.com/albertocavalcante/gvy/commit/3bc8aeff23d64955ed673ab4fdb81daab0687923))
* **codenarc:** accept the documented Jenkins profile opt-in ([#2756](https://github.com/albertocavalcante/gvy/issues/2756)) ([15dd4d4](https://github.com/albertocavalcante/gvy/commit/15dd4d4e613e3aea4b0466102b10bf984e5fc7bd)), closes [#1477](https://github.com/albertocavalcante/gvy/issues/1477)
* **codenarc:** anchor blank line advice on the class brace ([#2780](https://github.com/albertocavalcante/gvy/issues/2780)) ([8d453e6](https://github.com/albertocavalcante/gvy/commit/8d453e69126b2453a9cec52e00b394cf9659619e))
* **codenarc:** anchor unnecessary dot-class diagnostics ([#2939](https://github.com/albertocavalcante/gvy/issues/2939)) ([aaabda4](https://github.com/albertocavalcante/gvy/commit/aaabda4036bf71250cf83c97d8aa20f9ff59866c))
* **codenarc:** cap the Jenkins CPS rules at Warning ([#2763](https://github.com/albertocavalcante/gvy/issues/2763)) ([28aa6a9](https://github.com/albertocavalcante/gvy/commit/28aa6a97c7bd4e177833cd75488a2b22d4204325))
* **codenarc:** compile explicit Jenkins workspace rulesets ([#3091](https://github.com/albertocavalcante/gvy/issues/3091)) ([46aaf02](https://github.com/albertocavalcante/gvy/commit/46aaf026da5c81aad8eda4e601020283f9e08dc9))
* **codenarc:** compile later-phase rules under analysis policy ([#2630](https://github.com/albertocavalcante/gvy/issues/2630)) ([3af00eb](https://github.com/albertocavalcante/gvy/commit/3af00ebc777ba64d2fc0b522256040486a2079f3))
* **codenarc:** drop ClassNotSerializable from Jenkins profile ([#2743](https://github.com/albertocavalcante/gvy/issues/2743)) ([581d623](https://github.com/albertocavalcante/gvy/commit/581d623c13df373d824d6dd5938b4aba14f283de)), closes [#2718](https://github.com/albertocavalcante/gvy/issues/2718)
* **codenarc:** map project profiles to shipped rulesets ([#2984](https://github.com/albertocavalcante/gvy/issues/2984)) ([16293a2](https://github.com/albertocavalcante/gvy/commit/16293a23011bdfc64febfe88a26f7dbcebc56fa1))
* **codenarc:** report rules skipped on uncompilable files ([#2755](https://github.com/albertocavalcante/gvy/issues/2755)) ([784d01a](https://github.com/albertocavalcante/gvy/commit/784d01a4ae952c4210f2b8c27037f64923fc1f57)), closes [#2749](https://github.com/albertocavalcante/gvy/issues/2749)
* **codenarc:** resolve Jenkins annotations in CodeNarc compile ([#2764](https://github.com/albertocavalcante/gvy/issues/2764)) ([8e996fb](https://github.com/albertocavalcante/gvy/commit/8e996fb173865e8448a6b0a5301e0b23bd652f58))
* **codenarc:** run the Jenkins CPS rules on all Jenkins files ([#2774](https://github.com/albertocavalcante/gvy/issues/2774)) ([b99eed9](https://github.com/albertocavalcante/gvy/commit/b99eed92ae7d3854efcc9f2e4f1b4ffc66fedc66))
* **codenarc:** word the rules-skipped hint as an analysis limit ([#2805](https://github.com/albertocavalcante/gvy/issues/2805)) ([2c5cd08](https://github.com/albertocavalcante/gvy/commit/2c5cd082191d7701cc57ab9a89eb63076e0a87d9)), closes [#2776](https://github.com/albertocavalcante/gvy/issues/2776)
* **common:** preserve line end for newline offsets ([#2927](https://github.com/albertocavalcante/gvy/issues/2927)) ([f0aaa7a](https://github.com/albertocavalcante/gvy/commit/f0aaa7aca8bdb15190a0d27f5a078c9dc0de7dba)), closes [#2851](https://github.com/albertocavalcante/gvy/issues/2851)
* **compilation:** preserve scoped evidence during restamp ([#3081](https://github.com/albertocavalcante/gvy/issues/3081)) ([9850108](https://github.com/albertocavalcante/gvy/commit/9850108955df1ff6b4a550fe1571876a1a76247b))
* **compilation:** retire stale reflection classpaths ([#3013](https://github.com/albertocavalcante/gvy/issues/3013)) ([a6dd785](https://github.com/albertocavalcante/gvy/commit/a6dd785d0cc889965b5807ae4b492d1312e06f20))
* **compilation:** retry failed class directory stamps ([#2975](https://github.com/albertocavalcante/gvy/issues/2975)) ([3f515ef](https://github.com/albertocavalcante/gvy/commit/3f515ef020406612c0f204c39dea599448f9f669))
* **completion:** offer a variable with its declared type ([#2681](https://github.com/albertocavalcante/gvy/issues/2681)) ([e9647ae](https://github.com/albertocavalcante/gvy/commit/e9647aeeb7ff1b0a8f4f8630bc3e2913936d4314))
* **completion:** offer generated enum values() and valueOf ([#2656](https://github.com/albertocavalcante/gvy/issues/2656)) ([879950f](https://github.com/albertocavalcante/gvy/commit/879950fbe0d5c0efda9ee29eb79edab8f674be04))
* **completion:** offer workspace classes in an import ([#2744](https://github.com/albertocavalcante/gvy/issues/2744)) ([2f92194](https://github.com/albertocavalcante/gvy/commit/2f9219449a8533fb31208b12acf68b5feb9f92ee))
* **completion:** preserve shebangs and import line endings ([#2932](https://github.com/albertocavalcante/gvy/issues/2932)) ([8e3a149](https://github.com/albertocavalcante/gvy/commit/8e3a14963c5f90ee302a8a6080cbf7b941792798))
* **completion:** resolve members at occupied call names ([#2612](https://github.com/albertocavalcante/gvy/issues/2612)) ([0b4966f](https://github.com/albertocavalcante/gvy/commit/0b4966fb60c0b95d2b793a2235e31e63ee8a4dbe))
* **config:** preserve initialization options on live updates ([#3015](https://github.com/albertocavalcante/gvy/issues/3015)) ([750b3c2](https://github.com/albertocavalcante/gvy/commit/750b3c24acf13acdc2cfb2987a4afe53cd803b1d))
* **definition:** distinguish class refs from variable reads ([#2616](https://github.com/albertocavalcante/gvy/issues/2616)) ([b48421c](https://github.com/albertocavalcante/gvy/commit/b48421cb97fc65a3351da50d7029be628690cb12))
* **definition:** navigate a super call to its constructor ([#2682](https://github.com/albertocavalcante/gvy/issues/2682)) ([3c70a62](https://github.com/albertocavalcante/gvy/commit/3c70a62ba7c071599261ed8b87d7a66f8b428ad5))
* **definition:** no definition off a declaration name ([#2666](https://github.com/albertocavalcante/gvy/issues/2666)) ([c9d3770](https://github.com/albertocavalcante/gvy/commit/c9d377094acc0e9587949686395c524fde6c3894))
* **definition:** open classes from local, return and cast types ([#2787](https://github.com/albertocavalcante/gvy/issues/2787)) ([3e3fda7](https://github.com/albertocavalcante/gvy/commit/3e3fda7dfcf0085e34d47e7d083c9029bf19d86b))
* **definition:** open the class a member type names ([#2771](https://github.com/albertocavalcante/gvy/issues/2771)) ([7581255](https://github.com/albertocavalcante/gvy/commit/75812556ae00d84010fcfba5826ef0223a5a0812))
* **definition:** resolve implicit static calls ([#3002](https://github.com/albertocavalcante/gvy/issues/3002)) ([1960323](https://github.com/albertocavalcante/gvy/commit/1960323e547237fd3847cc07587e1bed971c6a95))
* **deps:** align immutable collections build systems ([#2924](https://github.com/albertocavalcante/gvy/issues/2924)) ([2ceddf8](https://github.com/albertocavalcante/gvy/commit/2ceddf875b9d588fd092c565a33767a4b3c47746))
* **deps:** update dependency astro to v7.4.14 ([#2900](https://github.com/albertocavalcante/gvy/issues/2900)) ([f3cc1e8](https://github.com/albertocavalcante/gvy/commit/f3cc1e86522448eb826f3b237f726c3c1dee64d5))
* **deps:** update dependency io.github.classgraph:classgraph to v4.8.201 ([#2902](https://github.com/albertocavalcante/gvy/issues/2902)) ([7396534](https://github.com/albertocavalcante/gvy/commit/7396534c288f12af8c8f348e55d9cbb3cdc45ea7))
* **deps:** update wire to v6.4.7 ([#2904](https://github.com/albertocavalcante/gvy/issues/2904)) ([9575ade](https://github.com/albertocavalcante/gvy/commit/9575ade796191c83d5c9ca86f21ec2ab3dc2c5f9))
* **diagnostics:** stop reporting println in Jenkins files ([#2809](https://github.com/albertocavalcante/gvy/issues/2809)) ([79a21e0](https://github.com/albertocavalcante/gvy/commit/79a21e0ca145d6d043eaf559ed88a3f4fd965e65)), closes [#2719](https://github.com/albertocavalcante/gvy/issues/2719)
* **diagnostics:** trim trailing compiler whitespace ([#2928](https://github.com/albertocavalcante/gvy/issues/2928)) ([f50e154](https://github.com/albertocavalcante/gvy/commit/f50e154655b2bde3f4f09a90cc4f9c8917b241f9))
* **editor:** avoid forced validator shutdown ([#3090](https://github.com/albertocavalcante/gvy/issues/3090)) ([ef83bf5](https://github.com/albertocavalcante/gvy/commit/ef83bf5fd0e70ac130afac8fc7f22a1632e3a4b4))
* **fmt:** preserve Groovy closure layout ([#2799](https://github.com/albertocavalcante/gvy/issues/2799)) ([b360be2](https://github.com/albertocavalcante/gvy/commit/b360be2e6bdc3a4f1305e224bbb6c66c675f19d7))
* **gls:** bound entry-point and hover hierarchy walks ([#3019](https://github.com/albertocavalcante/gvy/issues/3019)) ([8e30087](https://github.com/albertocavalcante/gvy/commit/8e30087bda5ffb959aed407cac3914e3e1390792))
* **gls:** bridge JUL startup logging to SLF4J ([#3018](https://github.com/albertocavalcante/gvy/issues/3018)) ([57e9853](https://github.com/albertocavalcante/gvy/commit/57e9853f5f04ec5a3b738b465815c2ae7e104852))
* **gls:** isolate the project classloader from server libs ([#2598](https://github.com/albertocavalcante/gvy/issues/2598)) ([4e76a39](https://github.com/albertocavalcante/gvy/commit/4e76a393c43ceca7e11380e150c6587816670403))
* **gls:** read hover class metadata from class files ([#2631](https://github.com/albertocavalcante/gvy/issues/2631)) ([48964a1](https://github.com/albertocavalcante/gvy/commit/48964a13428f176cc4b8d798aae6b42809118322)), closes [#2532](https://github.com/albertocavalcante/gvy/issues/2532)
* **gradle:** verify the isolated Gradle home before use ([#2619](https://github.com/albertocavalcante/gvy/issues/2619)) ([475fd9f](https://github.com/albertocavalcante/gvy/commit/475fd9f0be474ee5924b03e10576fed8d7cdb894)), closes [#1255](https://github.com/albertocavalcante/gvy/issues/1255)
* **highlight:** highlight nothing off a declaration name ([#2668](https://github.com/albertocavalcante/gvy/issues/2668)) ([484d5c0](https://github.com/albertocavalcante/gvy/commit/484d5c07d05dd58bc564ab66e04334d27603f658))
* **hover:** answer null when there is nothing to show ([#2669](https://github.com/albertocavalcante/gvy/issues/2669)) ([d5d4a93](https://github.com/albertocavalcante/gvy/commit/d5d4a937a9a7537fc4624966192ddb98f984f204))
* **hover:** echo a property access as the source wrote it ([#2686](https://github.com/albertocavalcante/gvy/issues/2686)) ([aa9bcae](https://github.com/albertocavalcante/gvy/commit/aa9bcae9955f0ce7b71a7fef0df87ad014a6f085))
* **hover:** keep string quotes in echoed calls and literals ([#2658](https://github.com/albertocavalcante/gvy/issues/2658)) ([7293441](https://github.com/albertocavalcante/gvy/commit/7293441239aa54ec5c01cf9d0597970c10cd1d6b))
* **hover:** keep the type arguments of a declared type ([#2676](https://github.com/albertocavalcante/gvy/issues/2676)) ([39a93ff](https://github.com/albertocavalcante/gvy/commit/39a93ff268a043a0dfa0f5cd930e276462b71994))
* **hover:** lead a method call with its resolved signature ([#2762](https://github.com/albertocavalcante/gvy/issues/2762)) ([e768741](https://github.com/albertocavalcante/gvy/commit/e76874101ef2e5ec5ba811dbd57dd6d86cba06e0))
* **hover:** lead a property access with its declaration ([#2758](https://github.com/albertocavalcante/gvy/issues/2758)) ([eb94fc4](https://github.com/albertocavalcante/gvy/commit/eb94fc4a55a60ec018027afccf3327c2cdb085f2))
* **hover:** name the class a super or this call constructs ([#2680](https://github.com/albertocavalcante/gvy/issues/2680)) ([cc4c3d3](https://github.com/albertocavalcante/gvy/commit/cc4c3d36dffdf72a84b9f59d63358902d8684009))
* **hover:** render package star imports safely ([#2938](https://github.com/albertocavalcante/gvy/issues/2938)) ([0d62eff](https://github.com/albertocavalcante/gvy/commit/0d62eff25b6713583928a9ad2f582a8f7af27c43))
* **hover:** report safe navigation only where it is used ([#2661](https://github.com/albertocavalcante/gvy/issues/2661)) ([b159249](https://github.com/albertocavalcante/gvy/commit/b159249dc1d8fc6f6332a927c01f1da072c67246))
* **hover:** resolve method calls with shared receiver evidence ([#2611](https://github.com/albertocavalcante/gvy/issues/2611)) ([0b6bae0](https://github.com/albertocavalcante/gvy/commit/0b6bae0d3abab0cd2fca86cd530bec6e38027b73))
* **hover:** show a constructor by its class name ([#2660](https://github.com/albertocavalcante/gvy/issues/2660)) ([6f273e9](https://github.com/albertocavalcante/gvy/commit/6f273e96de86f202cb67fe945eef25cae3c9f86e))
* **hover:** show a primitive variable's written type at uses ([#2670](https://github.com/albertocavalcante/gvy/issues/2670)) ([7a689be](https://github.com/albertocavalcante/gvy/commit/7a689be9427696dfa2e282b45e757c6ee3d12cc7))
* **hover:** show the declaration a property access reads ([#2663](https://github.com/albertocavalcante/gvy/issues/2663)) ([6bb266d](https://github.com/albertocavalcante/gvy/commit/6bb266d74e376569583e34da2693f95e133e6b00))
* **hover:** show the type a variable is declared with ([#2662](https://github.com/albertocavalcante/gvy/issues/2662)) ([a53c92f](https://github.com/albertocavalcante/gvy/commit/a53c92f516592939ccae7829671c33857a8c038f))
* **index:** include inherited workspace members ([#2613](https://github.com/albertocavalcante/gvy/issues/2613)) ([d0736cf](https://github.com/albertocavalcante/gvy/commit/d0736cfbb6844c437d1998b49fa2fd100e1a04a1))
* **inlay:** resolve inherited source parameter names ([#2614](https://github.com/albertocavalcante/gvy/issues/2614)) ([0c57f27](https://github.com/albertocavalcante/gvy/commit/0c57f279cc9d4d6e233f380b5297a45968d1fba7))
* **jenkins:** complete and document declarative node agents ([#3050](https://github.com/albertocavalcante/gvy/issues/3050)) ([ecdb76f](https://github.com/albertocavalcante/gvy/commit/ecdb76fe39f9b978f55eed9dd3960e8bac5c8025))
* **jenkins:** confine and bound plugin downloads ([#3000](https://github.com/albertocavalcante/gvy/issues/3000)) ([38b99b4](https://github.com/albertocavalcante/gvy/commit/38b99b40c041358eb5b8b638d329e3f1906a386e))
* **jenkins:** confine library names and gdslFile ([#2620](https://github.com/albertocavalcante/gvy/issues/2620)) ([58ae70e](https://github.com/albertocavalcante/gvy/commit/58ae70eb8796ccb121bbf95a72357a995b11ad13))
* **jenkins:** constrain generated stub parameter types ([#2982](https://github.com/albertocavalcante/gvy/issues/2982)) ([c67303b](https://github.com/albertocavalcante/gvy/commit/c67303b874c7e4b7ed2816717450882e8c09b00a))
* **jenkins:** create test plugin cache privately ([#2926](https://github.com/albertocavalcante/gvy/issues/2926)) ([39397f2](https://github.com/albertocavalcante/gvy/commit/39397f2f0c4cd7368f72f3ef30bde2b5f5717e05))
* **jenkins:** insert valid declarative agent directives ([#2976](https://github.com/albertocavalcante/gvy/issues/2976)) ([1179883](https://github.com/albertocavalcante/gvy/commit/117988333045eff8fa55b8b774153dfb79bbda74))
* **jenkins:** keep ambient core out of compilation ([#3079](https://github.com/albertocavalcante/gvy/issues/3079)) ([f722802](https://github.com/albertocavalcante/gvy/commit/f72280233c57488f249139a3e91075c24eb9f534))
* **jenkins:** match slash patterns relative to the workspace ([#2778](https://github.com/albertocavalcante/gvy/issues/2778)) ([962ece5](https://github.com/albertocavalcante/gvy/commit/962ece5799a6922980fe5e957787f546d59da732)), closes [#2736](https://github.com/albertocavalcante/gvy/issues/2736)
* **jenkins:** publish complete bounded library roots ([#3022](https://github.com/albertocavalcante/gvy/issues/3022)) ([3cb564a](https://github.com/albertocavalcante/gvy/commit/3cb564abd30bf7a218dd7bb7af426293b29b16ca))
* **jenkins:** reload plugin metadata on settings change ([#3071](https://github.com/albertocavalcante/gvy/issues/3071)) ([2cc29c4](https://github.com/albertocavalcante/gvy/commit/2cc29c4e4795a85f3b04ab073ded1bdf2f5aeedd))
* **jupyter:** report missing kernel variant argument ([#2922](https://github.com/albertocavalcante/gvy/issues/2922)) ([ca5f4c6](https://github.com/albertocavalcante/gvy/commit/ca5f4c64bcdaefb1ddad21735058b14d28ff2418))
* **lifecycle:** exit when client stdin closes without exit ([#2814](https://github.com/albertocavalcante/gvy/issues/2814)) ([6e43449](https://github.com/albertocavalcante/gvy/commit/6e43449e25d336335bd2665f36ed3961df2a7e9a))
* **lifecycle:** negotiate work-done progress capability ([#3011](https://github.com/albertocavalcante/gvy/issues/3011)) ([0a76981](https://github.com/albertocavalcante/gvy/commit/0a76981a6450ced8e184346d875fb09827236163))
* **lint:** reconcile gls detekt baseline after [#2867](https://github.com/albertocavalcante/gvy/issues/2867) and [#2895](https://github.com/albertocavalcante/gvy/issues/2895) ([#2906](https://github.com/albertocavalcante/gvy/issues/2906)) ([5a337fa](https://github.com/albertocavalcante/gvy/commit/5a337fad9dce3ddaa0cb64c6cdbf837d56a842f0))
* **lsp:** align parameter navigation and inherited rename ([#2605](https://github.com/albertocavalcante/gvy/issues/2605)) ([bb91cd8](https://github.com/albertocavalcante/gvy/commit/bb91cd8458b5fba426c1575fe1a26eff80f71e26))
* **parser:** answer compiler lookups from class files ([#2628](https://github.com/albertocavalcante/gvy/issues/2628)) ([cfbc7a2](https://github.com/albertocavalcante/gvy/commit/cfbc7a2ea9495181920041b330a1bce5ee11c8aa)), closes [#2532](https://github.com/albertocavalcante/gvy/issues/2532)
* **parser:** limit analysis-time AST transforms to Groovy core ([#2624](https://github.com/albertocavalcante/gvy/issues/2624)) ([8b5473f](https://github.com/albertocavalcante/gvy/commit/8b5473fafc17ae2f3ee5d293cbee09f272d0ad0b))
* **parser:** map bare CR diagnostic positions ([#2987](https://github.com/albertocavalcante/gvy/issues/2987)) ([3d9d970](https://github.com/albertocavalcante/gvy/commit/3d9d970814880eab202d54fd5e17148fd7fe943e))
* **parser:** prefer trait method over Trait$Helper in getNodeAt ([#2913](https://github.com/albertocavalcante/gvy/issues/2913)) ([123e41c](https://github.com/albertocavalcante/gvy/commit/123e41c48198172ecd69443c37415b5677641ce9))
* **ranges:** find a name past a same-named annotation ([#2674](https://github.com/albertocavalcante/gvy/issues/2674)) ([f03a6bd](https://github.com/albertocavalcante/gvy/commit/f03a6bda9e77254185fdea3f71170d363e85c986))
* **references:** find GString shorthand names and rename them ([#2654](https://github.com/albertocavalcante/gvy/issues/2654)) ([c5dbe41](https://github.com/albertocavalcante/gvy/commit/c5dbe412aed75a87e01e6a26252fae2454955b72))
* **references:** find references from a constructor's name ([#2687](https://github.com/albertocavalcante/gvy/issues/2687)) ([24810d0](https://github.com/albertocavalcante/gvy/commit/24810d0fca577ada3c062266d9ce8eef10cfb17f))
* **references:** need the caret on a declaration name ([#2664](https://github.com/albertocavalcante/gvy/issues/2664)) ([81e1922](https://github.com/albertocavalcante/gvy/commit/81e1922f2a477b0a0b56de5b8d87cc9fdcefdbde))
* **references:** track for-in loop variable bindings ([#3005](https://github.com/albertocavalcante/gvy/issues/3005)) ([95d536d](https://github.com/albertocavalcante/gvy/commit/95d536dc30cdb20f469eb4476ad80c57b339d6db))
* **rename:** refuse a rename whose caret is not on a name ([#2665](https://github.com/albertocavalcante/gvy/issues/2665)) ([84ffb9b](https://github.com/albertocavalcante/gvy/commit/84ffb9b2ba55a613eb8f1ec4f62345e7083c5a44))
* **rename:** rename a class named like a collector annotation ([#2684](https://github.com/albertocavalcante/gvy/issues/2684)) ([71d0bdd](https://github.com/albertocavalcante/gvy/commit/71d0bdd5a0e698effdf18a2f28f5b96c642476b6))
* **rename:** scope self-calls and enforce method rename binding ([#2867](https://github.com/albertocavalcante/gvy/issues/2867)) ([99c1046](https://github.com/albertocavalcante/gvy/commit/99c104623f962d0e2abe41d1b8ea3f5308241116))
* **review:** retain every unresolved PR thread ([#2929](https://github.com/albertocavalcante/gvy/issues/2929)) ([76e05c1](https://github.com/albertocavalcante/gvy/commit/76e05c1bd12657c42cf605b7179868d10b6f1361))
* **semantic:** deduplicate anonymous class tokens ([#2990](https://github.com/albertocavalcante/gvy/issues/2990)) ([59b4ad4](https://github.com/albertocavalcante/gvy/commit/59b4ad4f9b9575440e671c9054774d04da6dd3a1))
* **semantic:** prioritize Jenkins tokens on overlaps ([#3080](https://github.com/albertocavalcante/gvy/issues/3080)) ([a22a67d](https://github.com/albertocavalcante/gvy/commit/a22a67d22b05babe576beb6aef58045a5f046320))
* **semantics:** handle tuple destructuring safely without CCE ([#2868](https://github.com/albertocavalcante/gvy/issues/2868)) ([23b666a](https://github.com/albertocavalcante/gvy/commit/23b666ae56a9fd45a3d1388cd2247f285e852faf))
* **semantics:** keep wildcard dispatch on cycles ([#2978](https://github.com/albertocavalcante/gvy/issues/2978)) ([8e742d3](https://github.com/albertocavalcante/gvy/commit/8e742d3f670b640685ca54fd27ff44c99df6b397))
* **semantics:** show unresolved types honestly in editors ([#2615](https://github.com/albertocavalcante/gvy/issues/2615)) ([91ef2bf](https://github.com/albertocavalcante/gvy/commit/91ef2bf5d1f289ab306576f66fb7ccdd1876e0e9))
* **semantics:** type casts, coercions and ternaries ([#2667](https://github.com/albertocavalcante/gvy/issues/2667)) ([fdbddd0](https://github.com/albertocavalcante/gvy/commit/fdbddd0eeebfb06d1d9619710ae26317531b516a))
* **server:** resolve the home directory once at start-up ([#2625](https://github.com/albertocavalcante/gvy/issues/2625)) ([decbcde](https://github.com/albertocavalcante/gvy/commit/decbcde3da285b584158869ea8598fdbdbbb0b5a))
* **signature-help:** order GDK overloads deterministically ([#3010](https://github.com/albertocavalcante/gvy/issues/3010)) ([4acd64b](https://github.com/albertocavalcante/gvy/commit/4acd64bab7a5363990c30048b34c01eede8ecc09))
* **signature-help:** pick the active signature by arguments ([#2655](https://github.com/albertocavalcante/gvy/issues/2655)) ([670867d](https://github.com/albertocavalcante/gvy/commit/670867d3992325f491a7e8b84ff3a30d44f45949))
* **signature-help:** recover an open call before more code ([#2657](https://github.com/albertocavalcante/gvy/issues/2657)) ([c72872c](https://github.com/albertocavalcante/gvy/commit/c72872cc0226c4a2829632eecd672db8aaea3de5))
* **signature-help:** recover an open call with arguments ([#2659](https://github.com/albertocavalcante/gvy/issues/2659)) ([c387614](https://github.com/albertocavalcante/gvy/commit/c3876140eb41528896565cfc4fc5bbb0200bb5ce))
* **testing:** attach Spock iterations and widen reruns ([#3021](https://github.com/albertocavalcante/gvy/issues/3021)) ([0e6bb2e](https://github.com/albertocavalcante/gvy/commit/0e6bb2eec4c5e5016dcdee9a118a4a65dd13144c))
* **typedefinition:** find a type declared in another file ([#2739](https://github.com/albertocavalcante/gvy/issues/2739)) ([e0a5f20](https://github.com/albertocavalcante/gvy/commit/e0a5f205560dff70d0f827c5cb64d2234d1f6511))
* **types:** show a type variable as the variable ([#2679](https://github.com/albertocavalcante/gvy/issues/2679)) ([94354d5](https://github.com/albertocavalcante/gvy/commit/94354d5d299424ec4a8c5b20e170b69d4f720217))
* **vscode:** gate test debugging on runner support ([#3014](https://github.com/albertocavalcante/gvy/issues/3014)) ([762ae2c](https://github.com/albertocavalcante/gvy/commit/762ae2c2589fc889c1f60d72480c729ec01cec11))
* **vscode:** route bounded build output to native test run ([#2993](https://github.com/albertocavalcante/gvy/issues/2993)) ([55d56ab](https://github.com/albertocavalcante/gvy/commit/55d56ab89fd0258139d9633bff0fbb1064fcb198)), closes [#2966](https://github.com/albertocavalcante/gvy/issues/2966)
* **vscode:** sharpen the README banner on dense displays ([#2753](https://github.com/albertocavalcante/gvy/issues/2753)) ([42651ae](https://github.com/albertocavalcante/gvy/commit/42651ae791ebb97233fa6ac6d474289f389f7ab1))
* **vscode:** start the server outside the workspace ([#2623](https://github.com/albertocavalcante/gvy/issues/2623)) ([0869c91](https://github.com/albertocavalcante/gvy/commit/0869c91c9a25ee41f999c4a59c7817f9ef8b0a70))


### Performance Improvements

* **codeaction:** skip formatting for unrelated actions ([#2931](https://github.com/albertocavalcante/gvy/issues/2931)) ([173120f](https://github.com/albertocavalcante/gvy/commit/173120f68945f7c522b2d154c85f0f4a361b4d1c))

## [0.5.5](https://github.com/albertocavalcante/gvy/compare/v0.5.4...v0.5.5) (2026-12-12)


### Features

* **build-tool:** recognise Groovy 5.1 and 6.0 compatibility ([#2416](https://github.com/albertocavalcante/gvy/issues/2416)) ([6533b3f](https://github.com/albertocavalcante/gvy/commit/6533b3f21e0b91d5eec91d740b01c3907d55c976))
* **build:** add strict network policy foundations ([1e879b7](https://github.com/albertocavalcante/gvy/commit/1e879b7e81ebce0b9f3c9b4a59d25d7555c25e0b))
* **ci:** compare JUnit reports via a bounded batch CLI ([#1925](https://github.com/albertocavalcante/gvy/issues/1925)) ([075f65b](https://github.com/albertocavalcante/gvy/commit/075f65b461552b5eda2750a51402dab181f24d6f))
* **ci:** consume JUnit evidence through one Python caller ([#1927](https://github.com/albertocavalcante/gvy/issues/1927)) ([08d0f12](https://github.com/albertocavalcante/gvy/commit/08d0f12c886b20bba2a7935f88ea2273b1165e88))
* **diagnostics:** publish snapshot-bound analysis limits ([09fc315](https://github.com/albertocavalcante/gvy/commit/09fc315fd94298fd37eb250b8d071294db3caa51))
* **e2e:** add stable Linux child ownership primitives ([#1723](https://github.com/albertocavalcante/gvy/issues/1723)) ([a891c28](https://github.com/albertocavalcante/gvy/commit/a891c287e7ff42278f96a8673a1a77dc05feeae2))
* **e2e:** assess observed server runtime ([#1911](https://github.com/albertocavalcante/gvy/issues/1911)) ([b7e6657](https://github.com/albertocavalcante/gvy/commit/b7e6657a923f2fb24c73b1ae1cb48b3088540bac))
* **e2e:** capture bounded original transport bytes ([#1819](https://github.com/albertocavalcante/gvy/issues/1819)) ([40217aa](https://github.com/albertocavalcante/gvy/commit/40217aaa2467f8cd3559ef3ec32cb29aab91e22e))
* **e2e:** execute named checks with sealed outcomes ([#1783](https://github.com/albertocavalcante/gvy/issues/1783)) ([a8a845d](https://github.com/albertocavalcante/gvy/commit/a8a845d0aec1cb9cd637e640d6017ebb046c1051))
* **e2e:** model named observation outcomes ([#1770](https://github.com/albertocavalcante/gvy/issues/1770)) ([b9ecf14](https://github.com/albertocavalcante/gvy/commit/b9ecf14ea4c96039d22dc36a7eea1708de22927d))
* **e2e:** report named outcomes after full execution ([#1795](https://github.com/albertocavalcante/gvy/issues/1795)) ([c8085ce](https://github.com/albertocavalcante/gvy/commit/c8085cec3fdec3fad14edd677b6a698d1d805768))
* **e2e:** track named high-level request checks ([#1799](https://github.com/albertocavalcante/gvy/issues/1799)) ([55c0b45](https://github.com/albertocavalcante/gvy/commit/55c0b4519975c4b36ed56f96d3d271712e1ba4c8))
* **execution:** run and compile saved Groovy files ([#2044](https://github.com/albertocavalcante/gvy/issues/2044)) ([5428b97](https://github.com/albertocavalcante/gvy/commit/5428b97ed65fe3ed4bf1b2763019082260444184))
* **fmt:** refuse formatting edits that change the token stream ([#1581](https://github.com/albertocavalcante/gvy/issues/1581)) ([5b7b007](https://github.com/albertocavalcante/gvy/commit/5b7b007a8f50a0409ffd12318f0b9107eccf04c2))
* **gls:** report startup phase timings via groovy/serverStats ([#2515](https://github.com/albertocavalcante/gvy/issues/2515)) ([83ea246](https://github.com/albertocavalcante/gvy/commit/83ea2467312c5205f1e56d240af8897fe1c36ce6))
* **gradle:** report compiler source membership ([#2027](https://github.com/albertocavalcante/gvy/issues/2027)) ([43a091d](https://github.com/albertocavalcante/gvy/commit/43a091dc32ddabac275e7b9a76cc60f681d19ea4))
* **hover:** retire Core hover engine and alias core to native ([81fc6d5](https://github.com/albertocavalcante/gvy/commit/81fc6d521fcf839a153ec5f5d2fe748be9296cc0))
* **imports:** organize imports code action ([#2263](https://github.com/albertocavalcante/gvy/issues/2263)) ([b8cbc1a](https://github.com/albertocavalcante/gvy/commit/b8cbc1aa9dc42651ea1956538412397dd3a2e017)), closes [#2252](https://github.com/albertocavalcante/gvy/issues/2252)
* **imports:** quick fix to remove unused imports ([#2260](https://github.com/albertocavalcante/gvy/issues/2260)) ([2f4460e](https://github.com/albertocavalcante/gvy/commit/2f4460e8675219df74536011e1b582dc0d1dea09)), closes [#2252](https://github.com/albertocavalcante/gvy/issues/2252)
* **index:** detect retired declaration views ([#1810](https://github.com/albertocavalcante/gvy/issues/1810)) ([e9f72f9](https://github.com/albertocavalcante/gvy/commit/e9f72f9d19b4d541d0965772dcabc1be075aa7e9))
* **install:** make main CI installs deterministic ([#1999](https://github.com/albertocavalcante/gvy/issues/1999)) ([7542cd1](https://github.com/albertocavalcante/gvy/commit/7542cd1e63542ae7868aeace9524a20652a14104))
* **jenkins:** compose typed metadata into one catalogue ([c36ddf7](https://github.com/albertocavalcante/gvy/commit/c36ddf7da8e0fc5d75e46601165b74e79a38ead3))
* **jenkins:** fence captured library context publication ([#2052](https://github.com/albertocavalcante/gvy/issues/2052)) ([bebc20a](https://github.com/albertocavalcante/gvy/commit/bebc20a0f88a1948ef451e71d3833fc05156cfb1))
* **jvm-metadata:** add the facts builder module and class-file extraction ([#2526](https://github.com/albertocavalcante/gvy/issues/2526)) ([ee2251b](https://github.com/albertocavalcante/gvy/commit/ee2251b08a952dc6b781cbc3a6d3c26ab4c02d69))
* **jvm-metadata:** add the facts file format, writer and reader ([#2523](https://github.com/albertocavalcante/gvy/issues/2523)) ([2bc9825](https://github.com/albertocavalcante/gvy/commit/2bc982538102a2c11e9a565adf44eac359ba960c))
* **launcher:** add Kotlin/Native CLI preview ([#1769](https://github.com/albertocavalcante/gvy/issues/1769)) ([80ae0a6](https://github.com/albertocavalcante/gvy/commit/80ae0a651e6726c0d5017441ae170e4e5494e31c))
* **launcher:** support Windows and agent CLI workflows ([#1825](https://github.com/albertocavalcante/gvy/issues/1825)) ([3ed215c](https://github.com/albertocavalcante/gvy/commit/3ed215cf13bf9da73c362084cc0f17e67c9b1678))
* **logging:** add bounded safe metadata helpers ([#1792](https://github.com/albertocavalcante/gvy/issues/1792)) ([641f112](https://github.com/albertocavalcante/gvy/commit/641f1128322115218dff888d2c07326436dec7a4))
* **lsp-client:** script workspace, configuration and message replies ([#2545](https://github.com/albertocavalcante/gvy/issues/2545)) ([56c6ac5](https://github.com/albertocavalcante/gvy/commit/56c6ac5b034c8175a7ca0f60ca991ab887f770aa))
* **lsp:** accept atomic versioned buffer change batches ([#1856](https://github.com/albertocavalcante/gvy/issues/1856)) ([022a1e3](https://github.com/albertocavalcante/gvy/commit/022a1e349f41e7e4d85648b138716daf60208589))
* **lsp:** expose bounded server runtime facts ([#1857](https://github.com/albertocavalcante/gvy/issues/1857)) ([85cd9ce](https://github.com/albertocavalcante/gvy/commit/85cd9ce52001079c7944ebb3c27774f108a7b65a))
* **lsp:** expose terminal diagnostics requests ([#1754](https://github.com/albertocavalcante/gvy/issues/1754)) ([07553cf](https://github.com/albertocavalcante/gvy/commit/07553cf9bb4750177bd779dfdacd6c5260899e4d))
* **network:** add guarded HTTP transport ([#2030](https://github.com/albertocavalcante/gvy/issues/2030)) ([ad7cc4c](https://github.com/albertocavalcante/gvy/commit/ad7cc4c9e13fb7faedb8fdf91a633321ca25f853))
* **perf:** add a headless startup phase measurement tool ([#2522](https://github.com/albertocavalcante/gvy/issues/2522)) ([9004313](https://github.com/albertocavalcante/gvy/commit/900431358fdaf204a01967e0dee6ce43daf370d8))
* **perf:** add bounded profiling prerequisite checks ([386223e](https://github.com/albertocavalcante/gvy/commit/386223ef18b4e6de5a422ec242eafde04d54b8a5))
* **perf:** add bounded structural run evidence ([#1730](https://github.com/albertocavalcante/gvy/issues/1730)) ([4efc1eb](https://github.com/albertocavalcante/gvy/commit/4efc1eb4114c8ebc76d6357ce893f3891ed906eb))
* **semantics:** capture immutable declaration views ([#1755](https://github.com/albertocavalcante/gvy/issues/1755)) ([62a011f](https://github.com/albertocavalcante/gvy/commit/62a011f12cdcd9beceef74c63a475814c84e429f))
* **semantics:** lease classpath solver generations ([#1768](https://github.com/albertocavalcante/gvy/issues/1768)) ([223b664](https://github.com/albertocavalcante/gvy/commit/223b6642c585b642dd3e4d35bafcc250bfbf3cc9))
* **source:** add typed line and column coordinates ([#2419](https://github.com/albertocavalcante/gvy/issues/2419)) ([9632a55](https://github.com/albertocavalcante/gvy/commit/9632a55ed096f8c70fb8327f106f690b85c70389))
* **source:** apply ordered UTF-16 document changes ([#1834](https://github.com/albertocavalcante/gvy/issues/1834)) ([fbd40cc](https://github.com/albertocavalcante/gvy/commit/fbd40cc78b5f92fd5578a1837950cc39db38568b))
* **sources:** add verified source artifacts and type indexes ([#1934](https://github.com/albertocavalcante/gvy/issues/1934)) ([e95e872](https://github.com/albertocavalcante/gvy/commit/e95e87273fb60334e6ca7524c32ddf7b1f96490c))
* **test-client:** apply encoded simultaneous text edits ([#1803](https://github.com/albertocavalcante/gvy/issues/1803)) ([628407f](https://github.com/albertocavalcante/gvy/commit/628407fe2e7c866cf0d7d7ce673b186de0cbba63))
* **test-client:** prepare validated buffer edit plans ([#1806](https://github.com/albertocavalcante/gvy/issues/1806)) ([f1be5e1](https://github.com/albertocavalcante/gvy/commit/f1be5e177bbbff3e6c6948099ed0b5e55755eaf4))
* **test:** add bounded scenario reduction ([c38961f](https://github.com/albertocavalcante/gvy/commit/c38961faab31a3f0f335685fe93260540f09d352))
* **test:** verify owned packaged server launches ([26578e4](https://github.com/albertocavalcante/gvy/commit/26578e4d48678feaa3bc8f03dcfac57793b8f70b))
* **verification:** inspect original protocol evidence ([#1837](https://github.com/albertocavalcante/gvy/issues/1837)) ([68446d6](https://github.com/albertocavalcante/gvy/commit/68446d6e6b3e9cd144ed859fbe6e9c26a9fe3f11))
* **vscode:** recognize GDSL and add authoring snippets ([#2001](https://github.com/albertocavalcante/gvy/issues/2001)) ([f101e5b](https://github.com/albertocavalcante/gvy/commit/f101e5bf5a5a2fae42d0cfcadba838bcfc6e3d14))
* **vscode:** show snapshot-bound analysis limitations ([e24c112](https://github.com/albertocavalcante/gvy/commit/e24c112afacc4199e0fc9fa70d6edac529cb70bf))
* **zed:** add a grammar-free local JAR adapter ([#1816](https://github.com/albertocavalcante/gvy/issues/1816)) ([b0d5a9a](https://github.com/albertocavalcante/gvy/commit/b0d5a9aeaad9b4748d0b1469641f088be21bd79c))
* **zed:** add static Groovy delimiter pairs ([#1841](https://github.com/albertocavalcante/gvy/issues/1841)) ([efc8b2c](https://github.com/albertocavalcante/gvy/commit/efc8b2c1d68c763d3a5e5aa68898b484e2e6acd1))


### Bug Fixes

* **archive:** retain licensed corpus in source tarballs ([#1900](https://github.com/albertocavalcante/gvy/issues/1900)) ([e1fce13](https://github.com/albertocavalcante/gvy/commit/e1fce13ddd4ab477472f44bf8fbf84082d6c9bfd))
* **ast:** bind inspection to document snapshots ([#2033](https://github.com/albertocavalcante/gvy/issues/2033)) ([e85acc3](https://github.com/albertocavalcante/gvy/commit/e85acc3fac8352b6c6eadf6805597626ef77ae58))
* **ast:** qualify canonical snapshots and release loaders ([#2062](https://github.com/albertocavalcante/gvy/issues/2062)) ([256c4bb](https://github.com/albertocavalcante/gvy/commit/256c4bbacb986b31d1cde2b9e507d6207a797b7b))
* **bazel:** include JUnit XML reporting at test runtime ([#1939](https://github.com/albertocavalcante/gvy/issues/1939)) ([a725554](https://github.com/albertocavalcante/gvy/commit/a725554c8d459ad0054637f7ca8884a3c6ba04fe))
* **bazel:** package server source metadata ([#2086](https://github.com/albertocavalcante/gvy/issues/2086)) ([753e7aa](https://github.com/albertocavalcante/gvy/commit/753e7aa6be58a97b3a19fa555f7f502b4667acba))
* **bsp:** exit the Maven server promptly after build/exit ([#2234](https://github.com/albertocavalcante/gvy/issues/2234)) ([f3ad19c](https://github.com/albertocavalcante/gvy/commit/f3ad19c9482bc15ecc2769eacb0da4c0b8129aa0))
* **bsp:** publish scans and close state safely across threads ([#2497](https://github.com/albertocavalcante/gvy/issues/2497)) ([8604cde](https://github.com/albertocavalcante/gvy/commit/8604cde8361a16b1dd2d4a1729037913e6f59855))
* **bsp:** reject unimplemented Maven operations ([#1855](https://github.com/albertocavalcante/gvy/issues/1855)) ([741d466](https://github.com/albertocavalcante/gvy/commit/741d466707e1c7526e961a27c20f5c25a422b706))
* **bsp:** retain failures during workspace discovery ([#1862](https://github.com/albertocavalcante/gvy/issues/1862)) ([8ef8649](https://github.com/albertocavalcante/gvy/commit/8ef8649095847affacad0fe6a76fe7c1b1790e08))
* **bsp:** run BspSession cleanup once and drop its @Volatile ([#2477](https://github.com/albertocavalcante/gvy/issues/2477)) ([35f93b7](https://github.com/albertocavalcante/gvy/commit/35f93b706daa193abcc4d3089a83c954bd7dc8ab))
* **bsp:** stop Maven module cycles and resolve test artifactId ([#2128](https://github.com/albertocavalcante/gvy/issues/2128)) ([3d14ea0](https://github.com/albertocavalcante/gvy/commit/3d14ea010a172eae2395e45c2df1264a60a19e48))
* **build-tool:** bound Maven CLI fallback, use mvn.cmd on Windows ([#2110](https://github.com/albertocavalcante/gvy/issues/2110)) ([b84b787](https://github.com/albertocavalcante/gvy/commit/b84b78715d7ea84f3340415709829e71bd252b6c))
* **build-tool:** bound Maven CLI output, stop reader on interrupt ([#2214](https://github.com/albertocavalcante/gvy/issues/2214)) ([87db0dc](https://github.com/albertocavalcante/gvy/commit/87db0dcea99fb5b0aa124b3e046b196efee2939e))
* **build-tool:** decode BSP maven dependency modules ([#2095](https://github.com/albertocavalcante/gvy/issues/2095)) ([1da81da](https://github.com/albertocavalcante/gvy/commit/1da81da41f9cda00c73325a87b7779d759e32d7d))
* **build-tool:** give BSP server an exit grace and kill descendants ([#2121](https://github.com/albertocavalcante/gvy/issues/2121)) ([485559a](https://github.com/albertocavalcante/gvy/commit/485559aa3fd586fdf9f7ed2933e61c11e2da161a))
* **build-tool:** harden Maven CLI fallback and managed deps ([#2184](https://github.com/albertocavalcante/gvy/issues/2184)) ([dfa9a5b](https://github.com/albertocavalcante/gvy/commit/dfa9a5b316dc182b0d742d127bce9b4b689eb732))
* **build-tool:** honor Maven exclusions, keep partial resolution ([#2105](https://github.com/albertocavalcante/gvy/issues/2105)) ([7cf7131](https://github.com/albertocavalcante/gvy/commit/7cf7131c1da23b5bc8e0485a7b25fe3d191355b3))
* **build-tool:** make Gradle dependency tree cancellable ([#2215](https://github.com/albertocavalcante/gvy/issues/2215)) ([308a212](https://github.com/albertocavalcante/gvy/commit/308a212ed999de4dd6337e6aed3ea4ea69cff1de))
* **build-tool:** pool no Gradle connection after shutdown ([#2496](https://github.com/albertocavalcante/gvy/issues/2496)) ([1007b66](https://github.com/albertocavalcante/gvy/commit/1007b66d3c3bb9b9d68f411a7cb0dea3fe578748))
* **build-tool:** report unknown Groovy versions as unknown ([#2432](https://github.com/albertocavalcante/gvy/issues/2432)) ([f6177d4](https://github.com/albertocavalcante/gvy/commit/f6177d48554d0b306b722c932b900804cff8cb11))
* **build-tool:** resolve import-scope BOMs in embedded Maven ([#2213](https://github.com/albertocavalcante/gvy/issues/2213)) ([de20e83](https://github.com/albertocavalcante/gvy/commit/de20e838da4bf498e8c26c73b75e0c43a1c93740))
* **build-tool:** run Gradle dependency tree under daemon policy ([#2134](https://github.com/albertocavalcante/gvy/issues/2134)) ([677fe95](https://github.com/albertocavalcante/gvy/commit/677fe956e75c18195feee4b75c8ff6807bc7d094))
* **build-tool:** wait for killed processes; stop test hang ([#2428](https://github.com/albertocavalcante/gvy/issues/2428)) ([ea92b2c](https://github.com/albertocavalcante/gvy/commit/ea92b2c459d9646742c0c1fe15253bb1fb87f0fe))
* **build:** pin gson so resolution never lists versions ([#2437](https://github.com/albertocavalcante/gvy/issues/2437)) ([35dfda4](https://github.com/albertocavalcante/gvy/commit/35dfda4811f06fcf71ea3062e6078b9108f6c8a4))
* **build:** preserve Logback package versions in jars ([#1659](https://github.com/albertocavalcante/gvy/issues/1659)) ([6d6e0f5](https://github.com/albertocavalcante/gvy/commit/6d6e0f52304a4af18ab2ebcca17ed482328aad16))
* **build:** preserve test resource override precedence ([#2054](https://github.com/albertocavalcante/gvy/issues/2054)) ([3c3c9ee](https://github.com/albertocavalcante/gvy/commit/3c3c9eefbeb5ca503fc5694109bedb69101626cd))
* **build:** remove ineffective direnv JVM override ([#2045](https://github.com/albertocavalcante/gvy/issues/2045)) ([9c72966](https://github.com/albertocavalcante/gvy/commit/9c72966b00a3281bde500ce3bf24127931037d67))
* **build:** run licensing before parallel task actions ([#1947](https://github.com/albertocavalcante/gvy/issues/1947)) ([a5e310e](https://github.com/albertocavalcante/gvy/commit/a5e310e5f4cb61e747aa9cb771065dedfe492f01))
* **callhierarchy:** use the method name as selectionRange ([#2192](https://github.com/albertocavalcante/gvy/issues/2192)) ([d99919b](https://github.com/albertocavalcante/gvy/commit/d99919b48ed682fef8e14ff92e68e3f05c282931))
* **ci:** attribute lazy Kover warnings ([#1887](https://github.com/albertocavalcante/gvy/issues/1887)) ([2fb106a](https://github.com/albertocavalcante/gvy/commit/2fb106a37c410eb94f390a490119ee94a6f08251))
* **ci:** bound REUSE report parsing ([#2074](https://github.com/albertocavalcante/gvy/issues/2074)) ([7650c83](https://github.com/albertocavalcante/gvy/commit/7650c836603daac932ca71bce2223e57ddb919e0))
* **ci:** close runner compatibility and diagnostic gaps ([2714b92](https://github.com/albertocavalcante/gvy/commit/2714b9273401711f428a1ef23e4cc46804721366))
* **ci:** isolate macOS configuration cache state ([#2469](https://github.com/albertocavalcante/gvy/issues/2469)) ([1bb9bd7](https://github.com/albertocavalcante/gvy/commit/1bb9bd73f994a0c3f4aba2d49dc708ff378f4642))
* **ci:** keep the initiating cause when probe teardown stalls ([#2543](https://github.com/albertocavalcante/gvy/issues/2543)) ([19dfed3](https://github.com/albertocavalcante/gvy/commit/19dfed372f4f95e091d59e6a4dc832519c5282d2))
* **ci:** reject inconsistent or noisy REUSE success ([50aa561](https://github.com/albertocavalcante/gvy/commit/50aa56159de62b80af242ecd2e79755e11e8f6bc))
* **ci:** retain bounded runner notice evidence ([8aeedf3](https://github.com/albertocavalcante/gvy/commit/8aeedf3fc90d47cdf8d83646f442ac64401fcf92))
* **ci:** see Kotlin compiler warnings from the BTA runner ([#2520](https://github.com/albertocavalcante/gvy/issues/2520)) ([e86ef85](https://github.com/albertocavalcante/gvy/commit/e86ef851276ce5cd90e962852d8b4f526e6d7c89))
* **cli:** fail incomplete diagnostic checks ([#2546](https://github.com/albertocavalcante/gvy/issues/2546)) ([035c541](https://github.com/albertocavalcante/gvy/commit/035c541137dc4a41ab59f109ede957c2683c0e2f)), closes [#1710](https://github.com/albertocavalcante/gvy/issues/1710)
* **cli:** honor -o for text output and encode SARIF URIs ([#2109](https://github.com/albertocavalcante/gvy/issues/2109)) ([c6ccc6d](https://github.com/albertocavalcante/gvy/commit/c6ccc6deb468911636894583eea9a22cbf1d3180))
* **codeaction:** insert imports after license header and shebang ([#2115](https://github.com/albertocavalcante/gvy/issues/2115)) ([344a2be](https://github.com/albertocavalcante/gvy/commit/344a2bed35c381dcf77027d0bbe950998480a937)), closes [#2111](https://github.com/albertocavalcante/gvy/issues/2111)
* **codenarc:** apply codenarc.properties through a sanitizer ([#2137](https://github.com/albertocavalcante/gvy/issues/2137)) ([1f28e79](https://github.com/albertocavalcante/gvy/commit/1f28e79233e181015164bd21b2f98710fe374116))
* **codenarc:** convert zero-based blank-line rule indexes ([#2119](https://github.com/albertocavalcante/gvy/issues/2119)) ([0ce902e](https://github.com/albertocavalcante/gvy/commit/0ce902e60719474b09f8e76a07bfe5485d32177d))
* **codenarc:** delete the temp tree on shutdown ([#2132](https://github.com/albertocavalcante/gvy/issues/2132)) ([146e24e](https://github.com/albertocavalcante/gvy/commit/146e24e2fb2adb0d73f268ad48801f7251df2665))
* **codenarc:** make getter/setter and blank-line quick fixes apply ([#2130](https://github.com/albertocavalcante/gvy/issues/2130)) ([f3e5862](https://github.com/albertocavalcante/gvy/commit/f3e5862f9a5723c52c5cb8a621b27d400cd85f89)), closes [#2112](https://github.com/albertocavalcante/gvy/issues/2112) [#2113](https://github.com/albertocavalcante/gvy/issues/2113)
* **codenarc:** retain rejected configuration details ([df788f5](https://github.com/albertocavalcante/gvy/commit/df788f5b3c28d4cc062a50371de8bf14bb694f34))
* **completion:** index GDK extensions via transitive interfaces ([#2205](https://github.com/albertocavalcante/gvy/issues/2205)) ([d9e9916](https://github.com/albertocavalcante/gvy/commit/d9e9916ec2e06018a84fbb38feae9aabe7134c47))
* **completion:** look up GDK methods once across ancestors ([#2241](https://github.com/albertocavalcante/gvy/issues/2241)) ([e25d06c](https://github.com/albertocavalcante/gvy/commit/e25d06c50c019e41258afec0c14b635456c45eda))
* **completion:** offer GDK methods for binary ancestors ([#2197](https://github.com/albertocavalcante/gvy/issues/2197)) ([b53a7d4](https://github.com/albertocavalcante/gvy/commit/b53a7d4ce157cdfe72bcf9cf036a940309e83ad9)), closes [#1482](https://github.com/albertocavalcante/gvy/issues/1482)
* **completion:** use UTF16 line offsets for Spock bare-CR input ([#2201](https://github.com/albertocavalcante/gvy/issues/2201)) ([e18582b](https://github.com/albertocavalcante/gvy/commit/e18582b9821b3b35658aa418ec55d8b1db40962e))
* **coverage:** preserve Boolean coverage without fake counts ([#1779](https://github.com/albertocavalcante/gvy/issues/1779)) ([e75e7b9](https://github.com/albertocavalcante/gvy/commit/e75e7b978420606224913c4fcc991799d0ada6cd))
* **definition:** resolve super.method() to the superclass method ([#2193](https://github.com/albertocavalcante/gvy/issues/2193)) ([db2c7d8](https://github.com/albertocavalcante/gvy/commit/db2c7d886b83bd667be85908073737765213f632))
* **deps:** update dependency astro to v7.4.13 ([#2283](https://github.com/albertocavalcante/gvy/issues/2283)) ([2259f96](https://github.com/albertocavalcante/gvy/commit/2259f9606b83f5fef52208d45076c4a347e8c459))
* **deps:** update dependency ch.qos.logback:logback-core to v1.5.34 [security] ([#2316](https://github.com/albertocavalcante/gvy/issues/2316)) ([c112f6f](https://github.com/albertocavalcante/gvy/commit/c112f6fa66ea07d6ed1346c744391746be3c230d))
* **deps:** update dependency org.jetbrains.compose.material3:material3 to v1.9.0 ([#2223](https://github.com/albertocavalcante/gvy/issues/2223)) ([a1ca5e4](https://github.com/albertocavalcante/gvy/commit/a1ca5e4c70b5ac7f10bc6117f88409473652b6b9))
* **deps:** update dependency sharp to ^0.35.0 [security] ([#2320](https://github.com/albertocavalcante/gvy/issues/2320)) ([7fa0529](https://github.com/albertocavalcante/gvy/commit/7fa05290fb4b3890cd95e10b97f02a201758fb00))
* **deps:** update groovy digest to 4ff8bc4 ([#2154](https://github.com/albertocavalcante/gvy/issues/2154)) ([99d2fa1](https://github.com/albertocavalcante/gvy/commit/99d2fa1aa423fe02d076f42e2f2678efd7194506))
* **deps:** update groovy digest to a75d9eb ([#2190](https://github.com/albertocavalcante/gvy/issues/2190)) ([63d0a58](https://github.com/albertocavalcante/gvy/commit/63d0a58730680129fcc925880b8d193dd65caedb))
* **deps:** update jackson to 2.21.7 in Gradle and Bazel ([da4f8db](https://github.com/albertocavalcante/gvy/commit/da4f8db5646e392586c61162493694ce6794ac14))
* **deps:** update rust crate serde_json to v1.0.157 [security] ([#2542](https://github.com/albertocavalcante/gvy/issues/2542)) ([420b1b3](https://github.com/albertocavalcante/gvy/commit/420b1b33fee910d692f31157091a3942632baff7))
* **deps:** update Wire to 6.4.5 in Gradle and Bazel ([cac9b94](https://github.com/albertocavalcante/gvy/commit/cac9b94ce93c8acd4a995008b24bb509b540e78d))
* **diagnostics:** capture provider Jenkins mode ([#1699](https://github.com/albertocavalcante/gvy/issues/1699)) ([08a513f](https://github.com/albertocavalcante/gvy/commit/08a513fe345c0f19c079899598ac1a970ae38119))
* **diagnostics:** correct CodeNarc final-newline positions ([#1747](https://github.com/albertocavalcante/gvy/issues/1747)) ([8a44f2e](https://github.com/albertocavalcante/gvy/commit/8a44f2ea3ca1ec036de92adb9581afef84007186))
* **diagnostics:** expose conversion and ruleset faults ([#1681](https://github.com/albertocavalcante/gvy/issues/1681)) ([66ab255](https://github.com/albertocavalcante/gvy/commit/66ab255048c30bbaf1993906a0cdeef1dcb46aaa))
* **diagnostics:** propagate CodeNarc rule failures ([#1782](https://github.com/albertocavalcante/gvy/issues/1782)) ([4266e90](https://github.com/albertocavalcante/gvy/commit/4266e901315d050ed6b6a72d315187b9c79447e2))
* **diagnostics:** report custom rule failure outcomes ([#1682](https://github.com/albertocavalcante/gvy/issues/1682)) ([591981f](https://github.com/albertocavalcante/gvy/commit/591981fb130faea3f08e8c568f6894d0e9563681))
* **diagnostics:** retain CodeNarc analysis failures ([#1678](https://github.com/albertocavalcante/gvy/issues/1678)) ([5e532e0](https://github.com/albertocavalcante/gvy/commit/5e532e079be2192c432095c3c5e917484905093d))
* **diagnostics:** retain compiled provider context ([#1693](https://github.com/albertocavalcante/gvy/issues/1693)) ([8ce6c11](https://github.com/albertocavalcante/gvy/commit/8ce6c115a240e730fce948ee2411efdde57bd7a3))
* **diagnostics:** retain current analysis outcomes ([#1671](https://github.com/albertocavalcante/gvy/issues/1671)) ([c05fa4a](https://github.com/albertocavalcante/gvy/commit/c05fa4a56ca6854847d864550100c1cb23d78f75))
* **diagnostics:** retain imports for nested types ([#2024](https://github.com/albertocavalcante/gvy/issues/2024)) ([68abe40](https://github.com/albertocavalcante/gvy/commit/68abe40668bc027f2c64a79914f58ad1a6e4460f))
* **diagnostics:** retain provider collection outcomes ([#1662](https://github.com/albertocavalcante/gvy/issues/1662)) ([3b0adc2](https://github.com/albertocavalcante/gvy/commit/3b0adc2f61d9f7948c8e6d4ba6e1632c3b9a29f6))
* **distribution:** preserve packaged Groovy SDK identity ([#2470](https://github.com/albertocavalcante/gvy/issues/2470)) ([3922fe1](https://github.com/albertocavalcante/gvy/commit/3922fe11cade046f7553be3057361667d86f0af4))
* **docs:** hash manifest contributes for reference drift check ([#2146](https://github.com/albertocavalcante/gvy/issues/2146)) ([aeb99c1](https://github.com/albertocavalcante/gvy/commit/aeb99c1b388f69618c8ab05246950dad2e204e40))
* **docs:** restore focus after delayed search loads ([#2065](https://github.com/albertocavalcante/gvy/issues/2065)) ([c9f1da9](https://github.com/albertocavalcante/gvy/commit/c9f1da9a74be9f060b28b632d0c436a1d4f9d959))
* **docs:** validate browser journeys and accessible layouts ([#2025](https://github.com/albertocavalcante/gvy/issues/2025)) ([ab91272](https://github.com/albertocavalcante/gvy/commit/ab91272bde8c6d6e2d81ff85a6bc05ee3b5cc22e))
* **e2e:** advance automatic document versions ([#1663](https://github.com/albertocavalcante/gvy/issues/1663)) ([630162a](https://github.com/albertocavalcante/gvy/commit/630162abfb561878aabf125f759ef7186f93b60e))
* **e2e:** bound CLI output and confirm capture cleanup ([#1685](https://github.com/albertocavalcante/gvy/issues/1685)) ([c1e8de2](https://github.com/albertocavalcante/gvy/commit/c1e8de2dfe18ceb885e56d7e898a3b38e557c789))
* **e2e:** bound retained failure evidence ([#1807](https://github.com/albertocavalcante/gvy/issues/1807)) ([fcc0786](https://github.com/albertocavalcante/gvy/commit/fcc0786873285a8acb6fcd28e55b64fa4f743fc4))
* **e2e:** enforce scenario assertion schema ([3c7eddb](https://github.com/albertocavalcante/gvy/commit/3c7eddbc0979adb9a66f06d33260d8175a102a88))
* **e2e:** enforce scenario deadlines and CLI cleanup ([#1673](https://github.com/albertocavalcante/gvy/issues/1673)) ([2128b0b](https://github.com/albertocavalcante/gvy/commit/2128b0b605a40532ed82778f6a62c30b9e7a224d))
* **e2e:** guard golden updates and artifact paths ([#1645](https://github.com/albertocavalcante/gvy/issues/1645)) ([74eaa03](https://github.com/albertocavalcante/gvy/commit/74eaa030130a90e4b79261a6a41a7faad7f988b6))
* **e2e:** own session resources and verify server exit ([#1649](https://github.com/albertocavalcante/gvy/issues/1649)) ([0bc083c](https://github.com/albertocavalcante/gvy/commit/0bc083c33192251a64f847041e27cb54504d74c6))
* **e2e:** preserve arrivals and bound notification scans ([#1652](https://github.com/albertocavalcante/gvy/issues/1652)) ([b896edf](https://github.com/albertocavalcante/gvy/commit/b896edf35a2480dbc1ae5007e71c42482efd43ad))
* **e2e:** preserve cleanup failures in xfail results ([#1733](https://github.com/albertocavalcante/gvy/issues/1733)) ([5837981](https://github.com/albertocavalcante/gvy/commit/5837981403707ff5c54ccf8a18a34de2564a3e54))
* **e2e:** preserve custom request results ([#1914](https://github.com/albertocavalcante/gvy/issues/1914)) ([2a762e9](https://github.com/albertocavalcante/gvy/commit/2a762e982c227ee806f3a96cf3d8216bfdee0b4b))
* **e2e:** preserve exact numbers in rendered JSON ([#1790](https://github.com/albertocavalcante/gvy/issues/1790)) ([95e53ab](https://github.com/albertocavalcante/gvy/commit/95e53ab642e3def9055494b6ee2d16011a4727cb))
* **e2e:** preserve golden bytes and whitespace ([#1622](https://github.com/albertocavalcante/gvy/issues/1622)) ([2c3f995](https://github.com/albertocavalcante/gvy/commit/2c3f995c3c1a3afcd14b06b22a19c779e09328fa))
* **e2e:** preserve JSON before SDK union projections ([#1777](https://github.com/albertocavalcante/gvy/issues/1777)) ([4dcfed0](https://github.com/albertocavalcante/gvy/commit/4dcfed0032fb980dee5bb6459554a46553688493))
* **e2e:** preserve null and Kotlin DSL contracts ([#1641](https://github.com/albertocavalcante/gvy/issues/1641)) ([04e21be](https://github.com/albertocavalcante/gvy/commit/04e21be19466cac28be26458b0b3f9f4b0657d89))
* **e2e:** preserve raw JSON protocol payloads ([#1696](https://github.com/albertocavalcante/gvy/issues/1696)) ([6f17c8f](https://github.com/albertocavalcante/gvy/commit/6f17c8f1a0dbc6e2ae162cfeed13bd5fd4aeecd0))
* **e2e:** preserve scenario numeric precision ([#1703](https://github.com/albertocavalcante/gvy/issues/1703)) ([7945e8d](https://github.com/albertocavalcante/gvy/commit/7945e8d347f6b4fb0732a6ab5770859fd15e70bc))
* **e2e:** propagate JSON serialization failures ([b34e250](https://github.com/albertocavalcante/gvy/commit/b34e250462d793aedf2ae407199d91da4e5d99ef))
* **e2e:** propagate notification predicate failures ([#1766](https://github.com/albertocavalcante/gvy/issues/1766)) ([fa059f3](https://github.com/albertocavalcante/gvy/commit/fa059f32d65baec51a7dc2b991de2d0a45d8dcc4))
* **e2e:** reject invalid assertion checks before execution ([#1756](https://github.com/albertocavalcante/gvy/issues/1756)) ([97e6188](https://github.com/albertocavalcante/gvy/commit/97e618888fa5b2f1f9c88628471458262524b43b))
* **e2e:** reject unreadable fixture documents ([#1744](https://github.com/albertocavalcante/gvy/issues/1744)) ([38939c4](https://github.com/albertocavalcante/gvy/commit/38939c4b9c38f237956332767f6ae314128b3578))
* **e2e:** repair repro assertion contracts ([#1656](https://github.com/albertocavalcante/gvy/issues/1656)) ([6cca395](https://github.com/albertocavalcante/gvy/commit/6cca395588f26a4564913f94929f63ab4091e171))
* **e2e:** share one cleanup budget across CLI process and readers ([#2547](https://github.com/albertocavalcante/gvy/issues/2547)) ([985ed54](https://github.com/albertocavalcante/gvy/commit/985ed54c626c3e07da5521082cefff629737e5b8))
* **e2e:** wait for owned listener threads to exit ([#1661](https://github.com/albertocavalcante/gvy/issues/1661)) ([4472767](https://github.com/albertocavalcante/gvy/commit/447276739bd06e3060fe4a7703d4bf7fa2a83f93))
* **envrc:** read .sdkmanrc once and keep JAVA_VERSION intact ([#2533](https://github.com/albertocavalcante/gvy/issues/2533)) ([fb3e392](https://github.com/albertocavalcante/gvy/commit/fb3e392b981b2e6f55bdd706cf6cb5f1aad66b0d))
* **extension:** publish only verified JAR snapshots ([#1890](https://github.com/albertocavalcante/gvy/issues/1890)) ([4f0033c](https://github.com/albertocavalcante/gvy/commit/4f0033c6462696d43dcb648fc4a9d6cbf6b1f8df))
* **fmt:** consume released cast fix with safety checks ([#1658](https://github.com/albertocavalcante/gvy/issues/1658)) ([702b876](https://github.com/albertocavalcante/gvy/commit/702b876ceb42c2a1e7d2444b4ebf90e239129e47))
* **fmt:** keep enum closing brace spacing stable across passes ([#2220](https://github.com/albertocavalcante/gvy/issues/2220)) ([50d34b8](https://github.com/albertocavalcante/gvy/commit/50d34b85c48d354f629d89de076e0f191cf74659))
* **fmt:** keep whitespace inside strings and comments ([#1593](https://github.com/albertocavalcante/gvy/issues/1593)) ([0be66bc](https://github.com/albertocavalcante/gvy/commit/0be66bca4710e4468073f78f7bd4cc01930fda4e))
* **fmt:** preserve formatter pipeline failure outcomes ([#1737](https://github.com/albertocavalcante/gvy/issues/1737)) ([84a9cc1](https://github.com/albertocavalcante/gvy/commit/84a9cc1446f9753d514eabe4ef595de1b2855028))
* **fmt:** restore operators that AutoFormat drops from whitespace ([#2240](https://github.com/albertocavalcante/gvy/issues/2240)) ([07233df](https://github.com/albertocavalcante/gvy/commit/07233df86495182ff3bdaf7529b6b664662de474)), closes [#1609](https://github.com/albertocavalcante/gvy/issues/1609)
* **format:** parse transformed logging expressions ([#2026](https://github.com/albertocavalcante/gvy/issues/2026)) ([82ed11e](https://github.com/albertocavalcante/gvy/commit/82ed11e7fcc4f9be21e33827e62ed03241463cc1))
* **formatting:** count bare CR as a line break in the full range ([#2125](https://github.com/albertocavalcante/gvy/issues/2125)) ([f8ca5a6](https://github.com/albertocavalcante/gvy/commit/f8ca5a637e2b8a335ea88547cb04f90b5fd8f2f4)), closes [#2099](https://github.com/albertocavalcante/gvy/issues/2099)
* **formatting:** preserve cancellation and fatal failures ([#1688](https://github.com/albertocavalcante/gvy/issues/1688)) ([c793f55](https://github.com/albertocavalcante/gvy/commit/c793f555ad3499ae077e7d34801a89859933a823))
* **gls:** build class index snapshots off the service monitor ([#2491](https://github.com/albertocavalcante/gvy/issues/2491)) ([1dcc270](https://github.com/albertocavalcante/gvy/commit/1dcc270bc39e7a89df500f5e5c1de10508237e1b))
* **gls:** build each GDK index whole, once per classpath ([#2493](https://github.com/albertocavalcante/gvy/issues/2493)) ([8bb00f5](https://github.com/albertocavalcante/gvy/commit/8bb00f5d2b6704a8f652239f5b15d2347208c101))
* **gls:** convert engine definition columns from UTF-16 ([#2206](https://github.com/albertocavalcante/gvy/issues/2206)) ([25d350c](https://github.com/albertocavalcante/gvy/commit/25d350c99f26594eaa0a5fe654b38de8c64e90c9))
* **gls:** index class names without ClassGraph class info ([#2431](https://github.com/albertocavalcante/gvy/issues/2431)) ([23eed5d](https://github.com/albertocavalcante/gvy/commit/23eed5d61529154c7397a927e62d36a6c5ed7c7d))
* **gls:** merge service and Groovy extension descriptors in shadow jar ([d3c5d81](https://github.com/albertocavalcante/gvy/commit/d3c5d81c21137a264117a056a9313d3b068f7086))
* **gls:** read groovydoc per lookup, keep the editor's resolver ([#2502](https://github.com/albertocavalcante/gvy/issues/2502)) ([7c32585](https://github.com/albertocavalcante/gvy/commit/7c32585717b3882471a83caaa7fba339e0406a0d))
* **gls:** read the build-file watcher without the lock ([#2490](https://github.com/albertocavalcante/gvy/issues/2490)) ([59117bb](https://github.com/albertocavalcante/gvy/commit/59117bbe5a2766a2f78cb25bf92caf83408ca606))
* **gls:** read type definition context and text from one snapshot ([#2228](https://github.com/albertocavalcante/gvy/issues/2228)) ([264d4d4](https://github.com/albertocavalcante/gvy/commit/264d4d4f21c240e958a229de11e4e8d588e798e2))
* **gls:** report indexing and dependency progress in order ([#2499](https://github.com/albertocavalcante/gvy/issues/2499)) ([14966a3](https://github.com/albertocavalcante/gvy/commit/14966a3551ed2fa66ec85aef70876764c6aeec9e))
* **gls:** resolve definition from one compiled snapshot ([#2208](https://github.com/albertocavalcante/gvy/issues/2208)) ([6cdec93](https://github.com/albertocavalcante/gvy/commit/6cdec9358bf28cd67b3d7cf0c930eb3101296c98))
* **gls:** return definition result ranges in UTF-16 ([#2246](https://github.com/albertocavalcante/gvy/issues/2246)) ([7887a09](https://github.com/albertocavalcante/gvy/commit/7887a09ddb4be276379414321209fcef18109af7)), closes [#2216](https://github.com/albertocavalcante/gvy/issues/2216)
* **gls:** reuse shared full-document range in fix-all action ([#2204](https://github.com/albertocavalcante/gvy/issues/2204)) ([05a1bf6](https://github.com/albertocavalcante/gvy/commit/05a1bf65aeee6b5440c5ed958e5897e3baea3558))
* **gls:** select the Groovy version, worker and session at once ([#2503](https://github.com/albertocavalcante/gvy/issues/2503)) ([2274b7d](https://github.com/albertocavalcante/gvy/commit/2274b7dbc5f54c5562f7391f75ccc1c20579a7a9))
* **gls:** skip annotation arguments when finding a declared name ([#2210](https://github.com/albertocavalcante/gvy/issues/2210)) ([2744d3b](https://github.com/albertocavalcante/gvy/commit/2744d3ba098fe2401c8dc613400e4fdab6ba4eaf))
* **gls:** suspend class lookups while the class index builds ([#2498](https://github.com/albertocavalcante/gvy/issues/2498)) ([1281fe9](https://github.com/albertocavalcante/gvy/commit/1281fe9deed0656725408c63a7cf0352ea7d313d))
* **gls:** walk the workspace once per miss, timed from its start ([#2501](https://github.com/albertocavalcante/gvy/issues/2501)) ([9c4a8a6](https://github.com/albertocavalcante/gvy/commit/9c4a8a631dec95de4f361a38cd9b1105c0110441))
* **gradle:** cancel superseded dependency attempts ([#2035](https://github.com/albertocavalcante/gvy/issues/2035)) ([b3a36b3](https://github.com/albertocavalcante/gvy/commit/b3a36b31ad8a1109053185d2cac3b1fe5f1abb82))
* **gradle:** refresh dependencies when known build inputs change ([f8cba65](https://github.com/albertocavalcante/gvy/commit/f8cba65c5f3ed784d9fd5f1df2183320c9783d7a))
* **gradle:** refresh on build file deletion ([d44f61b](https://github.com/albertocavalcante/gvy/commit/d44f61b1942ba597d18047bc110876ba57f29b89))
* **gradle:** retain model leases until acknowledgement ([#2018](https://github.com/albertocavalcante/gvy/issues/2018)) ([a8a0db6](https://github.com/albertocavalcante/gvy/commit/a8a0db62eee2780c90ae9bbd900be375a88fdd20))
* **gradle:** unify runtime JVM compatibility evidence ([#2042](https://github.com/albertocavalcante/gvy/issues/2042)) ([9800344](https://github.com/albertocavalcante/gvy/commit/980034463b0796de1df609c5a32217dcc52dca83))
* **highlight:** highlight the identifier, not the whole declaration ([#2102](https://github.com/albertocavalcante/gvy/issues/2102)) ([4f076d7](https://github.com/albertocavalcante/gvy/commit/4f076d71eee78b8b6d99fd1fb0fa47d2fcb4f8d6)), closes [#2097](https://github.com/albertocavalcante/gvy/issues/2097)
* **hover:** answer from the request's own compile when cache cleared ([#2462](https://github.com/albertocavalcante/gvy/issues/2462)) ([f0cc614](https://github.com/albertocavalcante/gvy/commit/f0cc614a43a4020c6d864e360fbc04400334a738)), closes [#2457](https://github.com/albertocavalcante/gvy/issues/2457)
* **hover:** distinguish incomplete parses from changed buffers ([#2153](https://github.com/albertocavalcante/gvy/issues/2153)) ([597575c](https://github.com/albertocavalcante/gvy/commit/597575cce1edce354c84dce7062bf5cc946a1ec3))
* **hover:** ignore comments from another file for inherited members ([#2141](https://github.com/albertocavalcante/gvy/issues/2141)) ([7def2fd](https://github.com/albertocavalcante/gvy/commit/7def2fd5603ac7e5ce3cd2eb631c2edbbd7f54ce)), closes [#2138](https://github.com/albertocavalcante/gvy/issues/2138)
* **hover:** reject results from reopened documents ([6fdcf83](https://github.com/albertocavalcante/gvy/commit/6fdcf83679de13e1ef1f28765db38b491088d42e))
* **hover:** render module-resolved property types ([#2071](https://github.com/albertocavalcante/gvy/issues/2071)) ([c76f8ee](https://github.com/albertocavalcante/gvy/commit/c76f8eeccec40457ade2dc7da3fe4ce546433b4c))
* **hover:** use compiled types and precise symbol cards ([#1775](https://github.com/albertocavalcante/gvy/issues/1775)) ([a7cce22](https://github.com/albertocavalcante/gvy/commit/a7cce224e4477863584aa92a8f5eee651504b1b7))
* **imports:** preserve source annotations through AST transforms ([#1933](https://github.com/albertocavalcante/gvy/issues/1933)) ([00af40f](https://github.com/albertocavalcante/gvy/commit/00af40f4a28f219b06f1756b189e1cc23ab062e1))
* **install:** verify cached state and preserve failure evidence ([171dd2d](https://github.com/albertocavalcante/gvy/commit/171dd2d574024aae5c11bc5be6d06f4771a37b99))
* **jenkins:** generate valid plugin stubs ([#2059](https://github.com/albertocavalcante/gvy/issues/2059)) ([5941f8d](https://github.com/albertocavalcante/gvy/commit/5941f8de90e6e921b04bcdefbe631f281b332fe1))
* **jenkins:** generate valid plugin stubs ([#2059](https://github.com/albertocavalcante/gvy/issues/2059)) ([5941f8d](https://github.com/albertocavalcante/gvy/commit/5941f8de90e6e921b04bcdefbe631f281b332fe1))
* **jenkins:** isolate source declarations from legacy jars ([33a2376](https://github.com/albertocavalcante/gvy/commit/33a23764d5089ecd0b8dd67390c3f539cdbcfd68))
* **jenkins:** resolve vars/ steps from the first characters of the name ([#2198](https://github.com/albertocavalcante/gvy/issues/2198)) ([88b6352](https://github.com/albertocavalcante/gvy/commit/88b635296b1c7fb1f6d3ca0c7161068e6a4c6eaa))
* **jenkins:** scaffold generic collection parameters ([#2046](https://github.com/albertocavalcante/gvy/issues/2046)) ([f72ea82](https://github.com/albertocavalcante/gvy/commit/f72ea826d90aa6187cbf59c84d3cedbbfac291fd))
* **jenkins:** stop warning about an absent optional Maven repository ([#2304](https://github.com/albertocavalcante/gvy/issues/2304)) ([461f706](https://github.com/albertocavalcante/gvy/commit/461f706dd187c16c98c27efd10a96ea00a748400))
* **launcher:** pass ANSI-safe short paths to java on Windows ([#2583](https://github.com/albertocavalcante/gvy/issues/2583)) ([9ac381b](https://github.com/albertocavalcante/gvy/commit/9ac381b22aa8be5ce215b525621e71d49117fdf1)), closes [#1817](https://github.com/albertocavalcante/gvy/issues/1817)
* **license:** accept the renamed SOURCE_URL in export pinning ([#2511](https://github.com/albertocavalcante/gvy/issues/2511)) ([b9bcb29](https://github.com/albertocavalcante/gvy/commit/b9bcb29f0a6f992cbdab848a13d70f30c82e54fa))
* **license:** preserve exact benchmark fixture bytes ([#1871](https://github.com/albertocavalcante/gvy/issues/1871)) ([f5acb26](https://github.com/albertocavalcante/gvy/commit/f5acb2645d81bf146ef575f249164c6f0053d5e1))
* **license:** retain licenses in distributed artifacts ([#1824](https://github.com/albertocavalcante/gvy/issues/1824)) ([75d0d5f](https://github.com/albertocavalcante/gvy/commit/75d0d5f430c3332da142f33a3bccf5ba54d374ae))
* **logging:** bound installer diagnostic output ([#1898](https://github.com/albertocavalcante/gvy/issues/1898)) ([e064dd4](https://github.com/albertocavalcante/gvy/commit/e064dd400a9008efb6d19454bba47a7eb905242e))
* **logging:** bound server stderr rendering and routing ([#1926](https://github.com/albertocavalcante/gvy/issues/1926)) ([78dcf94](https://github.com/albertocavalcante/gvy/commit/78dcf942382405e58d90f4728920ff31dbf96890))
* **logging:** quiet routine analysis events ([#1758](https://github.com/albertocavalcante/gvy/issues/1758)) ([0820a29](https://github.com/albertocavalcante/gvy/commit/0820a295e39ee0a926bda85919e90cc571d9c0ab))
* **lsp:** answer failed definition lookups with an error, not empty ([#2449](https://github.com/albertocavalcante/gvy/issues/2449)) ([47a44e8](https://github.com/albertocavalcante/gvy/commit/47a44e866253c32ad7f16acb4f81643266586ddb)), closes [#2427](https://github.com/albertocavalcante/gvy/issues/2427)
* **lsp:** honor completion snippet capabilities ([df6bcab](https://github.com/albertocavalcante/gvy/commit/df6bcabae70b284d1863271f7a4b55da7dedfb0b))
* **lsp:** isolate shutdown waiters from the shared run ([#2242](https://github.com/albertocavalcante/gvy/issues/2242)) ([0fa847a](https://github.com/albertocavalcante/gvy/commit/0fa847ac96df739478d41cbcfff51d2f3207c538)), closes [#1860](https://github.com/albertocavalcante/gvy/issues/1860)
* **lsp:** preserve GDSL startup and first symbols ([#2006](https://github.com/albertocavalcante/gvy/issues/2006)) ([8e7ef09](https://github.com/albertocavalcante/gvy/commit/8e7ef090b5d9f3ad24f94dae249bcee9e5fe6c73))
* **lsp:** preserve syntax help and diagnose saved buffers ([#2029](https://github.com/albertocavalcante/gvy/issues/2029)) ([38f7f2b](https://github.com/albertocavalcante/gvy/commit/38f7f2b468a08824b97082191e73e2af7b9d297f))
* **lsp:** report incomplete references and definition errors ([#2429](https://github.com/albertocavalcante/gvy/issues/2429)) ([23401d4](https://github.com/albertocavalcante/gvy/commit/23401d4d4b3c84a14db84c4e66c75873cc354a16))
* **lsp:** serialize shutdown results as null ([#2061](https://github.com/albertocavalcante/gvy/issues/2061)) ([1067520](https://github.com/albertocavalcante/gvy/commit/10675205a4b6a777bf91d8452af21dbfd05ad903))
* **lsp:** serialize status messages with kotlinx ([#1724](https://github.com/albertocavalcante/gvy/issues/1724)) ([3441376](https://github.com/albertocavalcante/gvy/commit/344137626bd0514faa087aba62c3c3374f56bb81))
* **navigation:** convert UTF-16 columns for definition and signature help ([#2122](https://github.com/albertocavalcante/gvy/issues/2122)) ([3436d39](https://github.com/albertocavalcante/gvy/commit/3436d399ccd190778b8a6d0ea5365145eb10bc1a)), closes [#2098](https://github.com/albertocavalcante/gvy/issues/2098)
* **parser:** clarify incomplete syntax diagnostics ([#2005](https://github.com/albertocavalcante/gvy/issues/2005)) ([2c7db34](https://github.com/albertocavalcante/gvy/commit/2c7db3414c481689c63859b287ac105183047a44))
* **parser:** clarify unfinished import diagnostics ([#2002](https://github.com/albertocavalcante/gvy/issues/2002)) ([fcfb6e5](https://github.com/albertocavalcante/gvy/commit/fcfb6e5c2444ff283c489487a5626f5e84c6d4be))
* **parser:** isolate source-owned compiler failures ([#2031](https://github.com/albertocavalcante/gvy/issues/2031)) ([c81e48f](https://github.com/albertocavalcante/gvy/commit/c81e48f2afd31d3ae5421db5ea8442212c5a2269))
* **parser:** keep debug logging observational ([#1749](https://github.com/albertocavalcante/gvy/issues/1749)) ([c3615f5](https://github.com/albertocavalcante/gvy/commit/c3615f54e015f42b74a6ac8970ce0e947f43d18a))
* **parser:** keep token and hover offsets in UTF-16 ([#1894](https://github.com/albertocavalcante/gvy/issues/1894)) ([fe0da80](https://github.com/albertocavalcante/gvy/commit/fe0da802deecf1a38253755191dfb523f96355e6))
* **parser:** never run a dependency's annotation collector in analysis ([#2537](https://github.com/albertocavalcante/gvy/issues/2537)) ([b6b1539](https://github.com/albertocavalcante/gvy/commit/b6b15390baa685df059653a22e2f2e60b4292055)), closes [#2529](https://github.com/albertocavalcante/gvy/issues/2529) [#2531](https://github.com/albertocavalcante/gvy/issues/2531)
* **parser:** preserve compiler failure causes ([#2015](https://github.com/albertocavalcante/gvy/issues/2015)) ([9cf9d68](https://github.com/albertocavalcante/gvy/commit/9cf9d68cc73de8fb2bd3367e750d93c1af936d54))
* **parser:** read a dependency class again after it changes on disk ([#2535](https://github.com/albertocavalcante/gvy/issues/2535)) ([e06f125](https://github.com/albertocavalcante/gvy/commit/e06f12553ac7d16c7d9f8bfb68b3034e6db0060b)), closes [#2530](https://github.com/albertocavalcante/gvy/issues/2530)
* **parser:** report a hit hierarchy bound as unknown ([#2452](https://github.com/albertocavalcante/gvy/issues/2452)) ([5785494](https://github.com/albertocavalcante/gvy/commit/57854941e7479af22f35a4a19356c0eb358f795a)), closes [#2424](https://github.com/albertocavalcante/gvy/issues/2424)
* **parser:** respect workspace source boundaries ([#2041](https://github.com/albertocavalcante/gvy/issues/2041)) ([3136116](https://github.com/albertocavalcante/gvy/commit/3136116438bc650a3d18c3b21d7f28dad8266da6))
* **pr:** restore editing and validate helper behavior ([#1866](https://github.com/albertocavalcante/gvy/issues/1866)) ([fe95577](https://github.com/albertocavalcante/gvy/commit/fe955770d8897e809e45cd916fb2e8c870686aa7))
* **pr:** restore editing and validate helper behavior ([#1866](https://github.com/albertocavalcante/gvy/issues/1866)) ([fe95577](https://github.com/albertocavalcante/gvy/commit/fe955770d8897e809e45cd916fb2e8c870686aa7))
* **release:** package matching server and editor artifacts ([#1760](https://github.com/albertocavalcante/gvy/issues/1760)) ([dd3a3a2](https://github.com/albertocavalcante/gvy/commit/dd3a3a20a28a1854c879071092ba241e41343508))
* **release:** restore unified version state ([bb640a2](https://github.com/albertocavalcante/gvy/commit/bb640a2193668612846e8ba427be76ea99c59761))
* **rename:** allow all workspace folders and valid identifiers ([#2101](https://github.com/albertocavalcante/gvy/issues/2101)) ([15b1d78](https://github.com/albertocavalcante/gvy/commit/15b1d789c5177ba69579c369a43312ca47542cbc))
* **rename:** keep type parameters out of class edits ([#2460](https://github.com/albertocavalcante/gvy/issues/2460)) ([5c421a4](https://github.com/albertocavalcante/gvy/commit/5c421a45758b765db7665721489638c7495e34b1))
* **rename:** rename constructor declarations with their class ([#2439](https://github.com/albertocavalcante/gvy/issues/2439)) ([6a1282a](https://github.com/albertocavalcante/gvy/commit/6a1282a22fb7c1e5c384fd08e0b6a1b9328090ea))
* **rename:** rename every type use of a class or refuse ([#2444](https://github.com/albertocavalcante/gvy/issues/2444)) ([0140dda](https://github.com/albertocavalcante/gvy/commit/0140ddacbc2f4ba428f83aae1380b7d6a5bb8163)), closes [#2438](https://github.com/albertocavalcante/gvy/issues/2438)
* **sarif:** declare UTF-16 column units ([#1784](https://github.com/albertocavalcante/gvy/issues/1784)) ([ed8df71](https://github.com/albertocavalcante/gvy/commit/ed8df7123ed95bdc3a43f3ccca5f0e171cd87585))
* **semantics:** escape separators in symbol id member names ([#2445](https://github.com/albertocavalcante/gvy/issues/2445)) ([d6cfc35](https://github.com/albertocavalcante/gvy/commit/d6cfc35ba5580aa7e8daa2df1910fd3cdf7cf6dd)), closes [#2412](https://github.com/albertocavalcante/gvy/issues/2412)
* **semantics:** index constructors and their call sites ([#2436](https://github.com/albertocavalcante/gvy/issues/2436)) ([be00046](https://github.com/albertocavalcante/gvy/commit/be00046b148e382990d40a7dd8b0fbcc50412e4c))
* **semantics:** infer return types of workspace methods ([#1582](https://github.com/albertocavalcante/gvy/issues/1582)) ([6cc3c11](https://github.com/albertocavalcante/gvy/commit/6cc3c118c73497765510728c077d406531937a7f))
* **semantics:** preserve lexical declaration identity ([#1742](https://github.com/albertocavalcante/gvy/issues/1742)) ([6a12845](https://github.com/albertocavalcante/gvy/commit/6a12845227c8294793af7c7f3e94df345ca6afdd))
* **semantics:** release retired semantic contexts ([#1726](https://github.com/albertocavalcante/gvy/issues/1726)) ([8f696d0](https://github.com/albertocavalcante/gvy/commit/8f696d0db8e7a522fc901730c78f7dcef710c3b5))
* **shell:** preserve maintenance script failures ([#1840](https://github.com/albertocavalcante/gvy/issues/1840)) ([ed9a4ae](https://github.com/albertocavalcante/gvy/commit/ed9a4ae3e4881f477603e288986be143fd2cc4d3))
* **sources:** resolve timestamped sidecars and recover cache ([#1952](https://github.com/albertocavalcante/gvy/issues/1952)) ([1e178be](https://github.com/albertocavalcante/gvy/commit/1e178bee754dac2df975faa9b7c076f6982f4c65)), closes [#1950](https://github.com/albertocavalcante/gvy/issues/1950) [#1951](https://github.com/albertocavalcante/gvy/issues/1951)
* **startup:** warn when dependency resolution is partial ([#2209](https://github.com/albertocavalcante/gvy/issues/2209)) ([33bd976](https://github.com/albertocavalcante/gvy/commit/33bd97657e38fa28e4181e2bb992ee00165a57e9))
* **startup:** word progress end text for partial resolution ([#2243](https://github.com/albertocavalcante/gvy/issues/2243)) ([0c3efda](https://github.com/albertocavalcante/gvy/commit/0c3efda470c6ac81b279c3bb196cb5dcd1bd0002))
* **symbols:** answer empty workspace/symbol queries off the RPC thread ([#2133](https://github.com/albertocavalcante/gvy/issues/2133)) ([fa5c6e1](https://github.com/albertocavalcante/gvy/commit/fa5c6e10f74e84cfb0853af0a63e52ad395815cd)), closes [#2100](https://github.com/albertocavalcante/gvy/issues/2100)
* **symbols:** nest document outline and list source declarations ([#2261](https://github.com/albertocavalcante/gvy/issues/2261)) ([e60771c](https://github.com/albertocavalcante/gvy/commit/e60771c45aab334bbc3f9311b901e8461b586c1b)), closes [#1538](https://github.com/albertocavalcante/gvy/issues/1538) [#431](https://github.com/albertocavalcante/gvy/issues/431) [#1493](https://github.com/albertocavalcante/gvy/issues/1493)
* **test-client:** reject unapplied workspace edits ([#1813](https://github.com/albertocavalcante/gvy/issues/1813)) ([baa3a19](https://github.com/albertocavalcante/gvy/commit/baa3a19aee6a4fad663fe196e0492966aae01843))
* **testing:** error tests left unreported by a failed Gradle build ([#2163](https://github.com/albertocavalcante/gvy/issues/2163)) ([fd2f240](https://github.com/albertocavalcante/gvy/commit/fd2f240976265aa9cbcccc487a25c638f7ea286d))
* **testing:** preserve exact structural test selections ([#1930](https://github.com/albertocavalcante/gvy/issues/1930)) ([1781b7a](https://github.com/albertocavalcante/gvy/commit/1781b7a07ebf57b345ccb91b1bdc7daed7180d02))
* **testing:** read only Surefire reports of the current run ([#2235](https://github.com/albertocavalcante/gvy/issues/2235)) ([cb65afa](https://github.com/albertocavalcante/gvy/commit/cb65afaf2ad251361cb2d6e8fdc3fa0ed5a06f6a))
* **testing:** rerun discovery superseded by a refresh before a run ([#2196](https://github.com/albertocavalcante/gvy/issues/2196)) ([b155ba9](https://github.com/albertocavalcante/gvy/commit/b155ba96e3596305f8e9c3da7d4ad79433026dd2)), closes [#2161](https://github.com/albertocavalcante/gvy/issues/2161)
* **testing:** run the coverage report as a separate optional step ([#2237](https://github.com/albertocavalcante/gvy/issues/2237)) ([353eaf3](https://github.com/albertocavalcante/gvy/commit/353eaf322adc735e31924a00d110ba68d52d3180))
* **testing:** treat suites extending a base spec as incomplete ([#2207](https://github.com/albertocavalcante/gvy/issues/2207)) ([a7623cb](https://github.com/albertocavalcante/gvy/commit/a7623cb05bedc222f80f14dc732d4ed21fdbe4f6))
* **viz:** guard Groovy ranges and isolate converter IDs ([#1684](https://github.com/albertocavalcante/gvy/issues/1684)) ([1fb2511](https://github.com/albertocavalcante/gvy/commit/1fb25113c80bf59c97ec4bdf9242dce95827e09f))
* **viz:** move desktop parsing and I/O off the UI thread ([#1697](https://github.com/albertocavalcante/gvy/issues/1697)) ([b751eda](https://github.com/albertocavalcante/gvy/commit/b751eda6ab8ed4f0607814f563591153e329c86c))
* **viz:** offer visualizer area in issue wizard ([#1680](https://github.com/albertocavalcante/gvy/issues/1680)) ([370747b](https://github.com/albertocavalcante/gvy/commit/370747b9e363fe528e452c7968a1f6d19269d68c))
* **viz:** preserve caret during AST navigation ([#1692](https://github.com/albertocavalcante/gvy/issues/1692)) ([d102952](https://github.com/albertocavalcante/gvy/commit/d102952cf76916580b11118a7d24d26c9de5183b))
* **viz:** preserve installed apps during replacement ([#1698](https://github.com/albertocavalcante/gvy/issues/1698)) ([ce511d1](https://github.com/albertocavalcante/gvy/commit/ce511d1b9ef107983618eb26ad8bc74002a71419))
* **viz:** provide verified Rewrite source ranges ([#1683](https://github.com/albertocavalcante/gvy/issues/1683)) ([58e9424](https://github.com/albertocavalcante/gvy/commit/58e94245468a9feefb67eb620ee5789ea0a39966))
* **viz:** retain converter metadata ([#1672](https://github.com/albertocavalcante/gvy/issues/1672)) ([a665644](https://github.com/albertocavalcante/gvy/commit/a6656446a7b978fa73c698397a8eceeee3c2967d))
* **viz:** virtualize AST rows and reveal selections ([#1679](https://github.com/albertocavalcante/gvy/issues/1679)) ([3ae2c18](https://github.com/albertocavalcante/gvy/commit/3ae2c18cbb283067fad0d90b19b7c2018b8401b3))
* **vscode:** bound server diagnostic lines ([#1753](https://github.com/albertocavalcante/gvy/issues/1753)) ([2cf7114](https://github.com/albertocavalcante/gvy/commit/2cf71142638198975d3248f5d8ea33ac63c0fda9))
* **vscode:** bound test output and report lost results ([#1764](https://github.com/albertocavalcante/gvy/issues/1764)) ([d8cbe51](https://github.com/albertocavalcante/gvy/commit/d8cbe51c14dc0a6f3b85aab0f94f7d7e2a835acb))
* **vscode:** compare complete semantic versions accurately ([4969ad1](https://github.com/albertocavalcante/gvy/commit/4969ad1b9af4632eccbc0101e28d4c81ac97b34b))
* **vscode:** create specs exclusively and release AST fixtures ([2e21606](https://github.com/albertocavalcante/gvy/commit/2e2160690cbcd904fbd368af8632f9defffc5084))
* **vscode:** enforce AI tool policy on every call ([#1788](https://github.com/albertocavalcante/gvy/issues/1788)) ([c314f06](https://github.com/albertocavalcante/gvy/commit/c314f069d378e26c6603c3eb33c13c777fd9c721))
* **vscode:** insert the Foojay plugin where Gradle accepts it ([#2143](https://github.com/albertocavalcante/gvy/issues/2143)) ([04e1b79](https://github.com/albertocavalcante/gvy/commit/04e1b79b260acfec26c5c6fddc8d001f210c66b4))
* **vscode:** keep generated specs inside the workspace folder ([#2106](https://github.com/albertocavalcante/gvy/issues/2106)) ([4e8a12e](https://github.com/albertocavalcante/gvy/commit/4e8a12ea525ca0b8dcadb41c7912a5ae2574c56a))
* **vscode:** keep JVM diagnostics off the LSP stdout channel ([311ab02](https://github.com/albertocavalcante/gvy/commit/311ab025012f824cd16c8e11c0e9eca2bcef1a94))
* **vscode:** open the real java home setting and accept Jenkinsfiles in AST ([#2135](https://github.com/albertocavalcante/gvy/issues/2135)) ([b4c33fd](https://github.com/albertocavalcante/gvy/commit/b4c33fd5ec75a09782337e8c2f7946179a545d34))
* **vscode:** preserve Jenkins fixture cleanup failures ([#2055](https://github.com/albertocavalcante/gvy/issues/2055)) ([02ed058](https://github.com/albertocavalcante/gvy/commit/02ed0586f2aff86583f1ad797072b626a83e9104))
* **vscode:** prompt once for restarts and apply dynamic settings ([#2140](https://github.com/albertocavalcante/gvy/issues/2140)) ([4bec69a](https://github.com/albertocavalcante/gvy/commit/4bec69ade7f95b9f5225fc3bc2bd014b3177379f))
* **vscode:** prompt once when the java home command changes setting ([#2200](https://github.com/albertocavalcante/gvy/issues/2200)) ([39db159](https://github.com/albertocavalcante/gvy/commit/39db15935d063e4f2140e204f373a61466ef9b14))
* **vscode:** render server status text literally ([#1780](https://github.com/albertocavalcante/gvy/issues/1780)) ([d8fb281](https://github.com/albertocavalcante/gvy/commit/d8fb2810282e1e5d42f150ab1001aa253b437e9e))
* **vscode:** retry failed first start and schedule update checks early ([#2120](https://github.com/albertocavalcante/gvy/issues/2120)) ([d5aceab](https://github.com/albertocavalcante/gvy/commit/d5aceab603e2a909b9db1837c2f62b0c8eb84689))
* **vscode:** route client diagnostics through a bounded, redacting sink ([#2551](https://github.com/albertocavalcante/gvy/issues/2551)) ([9eaeb6f](https://github.com/albertocavalcante/gvy/commit/9eaeb6fb02b89c55a4817bf376a0205ee7f126ce))
* **vscode:** share current dependency-tree reads ([#1796](https://github.com/albertocavalcante/gvy/issues/1796)) ([aad1039](https://github.com/albertocavalcante/gvy/commit/aad1039867e3e131c0afc5df135127ec70ed14fc))
* **vscode:** validate test targets and coverage intent ([#1797](https://github.com/albertocavalcante/gvy/issues/1797)) ([e09392e](https://github.com/albertocavalcante/gvy/commit/e09392e53fd8bc9eee5d71e110dfcbb6c79534aa))
* **workspace:** list sources under nested source roots once ([#2202](https://github.com/albertocavalcante/gvy/issues/2202)) ([1b164b8](https://github.com/albertocavalcante/gvy/commit/1b164b8a25b2806f8fdd8b6a20d64008277f867d))
* **zed:** preflight the selected Java executable ([#1835](https://github.com/albertocavalcante/gvy/issues/1835)) ([9f16371](https://github.com/albertocavalcante/gvy/commit/9f1637190fa9e71828f056b26748597ef2bc7798))


### Performance Improvements

* **client:** memory-friendly JVM defaults merged with user vmargs ([6040dde](https://github.com/albertocavalcante/gvy/commit/6040ddef544f4d755ce8e6269678ff8c00084801)), closes [#1566](https://github.com/albertocavalcante/gvy/issues/1566)
* **gls:** create the CLI terminal lazily so LSP startup skips it ([718f8c4](https://github.com/albertocavalcante/gvy/commit/718f8c4fa06764ff189aa0e93ce4ef89eea640b6))
* **gls:** hoist per-call regexes into shared constants ([#2447](https://github.com/albertocavalcante/gvy/issues/2447)) ([4e6388a](https://github.com/albertocavalcante/gvy/commit/4e6388a8e2def6f4f76f2f077571fe082c489428)), closes [#2420](https://github.com/albertocavalcante/gvy/issues/2420)
* **gradle:** idle timeout and release for LSP-spawned Gradle daemons ([050bf57](https://github.com/albertocavalcante/gvy/commit/050bf576450ae364562d017fdc045d40cdae4452)), closes [#1567](https://github.com/albertocavalcante/gvy/issues/1567)
* **semantics:** reuse immutable declaration views ([#1893](https://github.com/albertocavalcante/gvy/issues/1893)) ([0461954](https://github.com/albertocavalcante/gvy/commit/046195408ee1d56e9ee045cd40ae8982ee5452bd))
* **test:** add focused harness verification task ([#1745](https://github.com/albertocavalcante/gvy/issues/1745)) ([cc6d290](https://github.com/albertocavalcante/gvy/commit/cc6d2904feb60ddfbc707aa249fa7bc10e4a6030))
* **test:** relocate pure caches and refresh E2E ([#1763](https://github.com/albertocavalcante/gvy/issues/1763)) ([010b0ba](https://github.com/albertocavalcante/gvy/commit/010b0ba06932dc07f33d6e49c16e2c0509d01a78))

## [0.5.4](https://github.com/albertocavalcante/gvy/compare/v0.5.3...v0.5.4) (2026-11-02)


### Features

* **gls:** find references and incoming calls across files ([#1112](https://github.com/albertocavalcante/gvy/issues/1112)) ([8dc2518](https://github.com/albertocavalcante/gvy/commit/8dc2518593e2dacbcba1aa15872c7cc20bffff86))


### Bug Fixes

* **gls:** debounce diagnostics, exit when the editor dies, enforce maxWorkspaceFiles ([#1108](https://github.com/albertocavalcante/gvy/issues/1108)) ([96946d7](https://github.com/albertocavalcante/gvy/commit/96946d78408dbda3e28b545a722927e9aff37dd5))
* **gls:** report the identifier, and only reachable calls, as references ([#1111](https://github.com/albertocavalcante/gvy/issues/1111)) ([bace154](https://github.com/albertocavalcante/gvy/commit/bace154c330f212b5159cecdcab0ff990cea2aad))


### Performance Improvements

* **gls:** stop compiles when the request that started them is cancelled ([#1123](https://github.com/albertocavalcante/gvy/issues/1123)) ([413bdb7](https://github.com/albertocavalcante/gvy/commit/413bdb792d159c66998c76109a26eb4975fc8819))


### Reverts

* **vscode:** restore pnpm.onlyBuiltDependencies in the extension package.json ([#1117](https://github.com/albertocavalcante/gvy/issues/1117)) ([251dbcc](https://github.com/albertocavalcante/gvy/commit/251dbcc9f87c66b71f2bf4349655e0564ebf03ea))

## [0.5.3](https://github.com/albertocavalcante/gvy/compare/v0.5.2...v0.5.3) (2026-11-02)


### Features

* **vscode:** add groovy.server.vmargs and document GitHub release installs ([#1106](https://github.com/albertocavalcante/gvy/issues/1106)) ([d98b340](https://github.com/albertocavalcante/gvy/commit/d98b340ee0cc32bd417252eab59baf56c831f850))


### Bug Fixes

* **bsp:** replay compilation events to clients that join a running compile ([#1102](https://github.com/albertocavalcante/gvy/issues/1102)) ([5222af9](https://github.com/albertocavalcante/gvy/commit/5222af9924a3ff9bc0c3ac78f4b194b8e96d4487))
* **gls:** compile each file together with the other open, unsaved files ([#1103](https://github.com/albertocavalcante/gvy/issues/1103)) ([94c39a4](https://github.com/albertocavalcante/gvy/commit/94c39a4fb54e74f46a15a36dc29f09a6dacdde7a))
* **gls:** make rename replace only the symbol's name ([#1105](https://github.com/albertocavalcante/gvy/issues/1105)) ([80529f0](https://github.com/albertocavalcante/gvy/commit/80529f0b244173856d71d5404f097b8819812881))

## [0.5.2](https://github.com/albertocavalcante/gvy/compare/v0.5.1...v0.5.2) (2026-11-02)


### Bug Fixes

* **vscode:** run Gradle tests whose names or paths cmd keeps literal in quotes ([#1094](https://github.com/albertocavalcante/gvy/issues/1094)) ([1184e87](https://github.com/albertocavalcante/gvy/commit/1184e8727b6ccae6bacebf40c319519beb0a4751))

## [0.5.1](https://github.com/albertocavalcante/gvy/compare/v0.5.0...v0.5.1) (2026-11-02)


### Bug Fixes

* **bazel:** put the runtime jars Gradle gets transitively on test classpaths ([#1092](https://github.com/albertocavalcante/gvy/issues/1092)) ([2becf58](https://github.com/albertocavalcante/gvy/commit/2becf58a8c8a89944eb272347ae6281e34ce7f82))
* **release:** build release artifacts from gls/ with pnpm ([#1091](https://github.com/albertocavalcante/gvy/issues/1091)) ([ff5161d](https://github.com/albertocavalcante/gvy/commit/ff5161dd821f9b2eda80847e7d3149c79a6f6c95))

## [0.5.0](https://github.com/albertocavalcante/gvy/compare/v0.4.8...v0.5.0) (2026-11-02)


### ⚠ BREAKING CHANGES

* **indexer:** every method symbol with parameters changes in SCIP and LSIF output; consumers must re-index.
* **codenarc:** Jenkins ruleset no longer includes generic CodeNarc rules
* **ext:** Extension now requires pnpm instead of npm
* **cli:** None - CLI interface remains compatible

### Features

* add make targets to install extension to VS Code forks ([#486](https://github.com/albertocavalcante/gvy/issues/486)) ([dec71bc](https://github.com/albertocavalcante/gvy/commit/dec71bc356740b353b27454cd8e1f62c8314a01d))
* Add SCIP/LSIF index export support ([#579](https://github.com/albertocavalcante/gvy/issues/579)) ([918d21c](https://github.com/albertocavalcante/gvy/commit/918d21c812a01013f9a163eb4895a17b9f92ba45))
* add server log level configuration with VSCode UX ([#509](https://github.com/albertocavalcante/gvy/issues/509)) ([ba86cf6](https://github.com/albertocavalcante/gvy/commit/ba86cf6412e891289c5fae5d66a0207220251efe))
* **agent:** exclude lock files from AI diff analysis ([#966](https://github.com/albertocavalcante/gvy/issues/966)) ([12319b5](https://github.com/albertocavalcante/gvy/commit/12319b525aa93faba2646e852967cf791480bb4d))
* **arch:** introduce ProjectStrategy pattern for project-type decoupling ([#724](https://github.com/albertocavalcante/gvy/issues/724)) ([e05aac1](https://github.com/albertocavalcante/gvy/commit/e05aac1bb111ce1cce8a8b7cc898e35a67e1c372)), closes [#700](https://github.com/albertocavalcante/gvy/issues/700)
* **bsp:** add Maven BSP server implementation ([#814](https://github.com/albertocavalcante/gvy/issues/814)) ([69098c1](https://github.com/albertocavalcante/gvy/commit/69098c13a1b0a037d335ec9b8e4659b4c4855bb0))
* **bsp:** add reusable BSP core infrastructure ([#709](https://github.com/albertocavalcante/gvy/issues/709)) ([31ada3f](https://github.com/albertocavalcante/gvy/commit/31ada3f072565d5e332a3d988fd226cc865df662))
* **build-tool:** add ErrorMessages with actionable user guidance ([#685](https://github.com/albertocavalcante/gvy/issues/685)) ([a1ccbd3](https://github.com/albertocavalcante/gvy/commit/a1ccbd389a47a5adb490a8586b96344d093ebde4))
* **build-tool:** add Warning status and WorkspaceResolution.status field ([#687](https://github.com/albertocavalcante/gvy/issues/687)) ([6f05ff3](https://github.com/albertocavalcante/gvy/commit/6f05ff3df70b618e615e88af28f80c35992fd1d7))
* **build-tool:** reliability and error handling improvements ([#682](https://github.com/albertocavalcante/gvy/issues/682)) ([9cb377a](https://github.com/albertocavalcante/gvy/commit/9cb377ae2d2aa1a68209869132e07c745efc8bea))
* **build:** add Bazel 9 dual build system setup ([#822](https://github.com/albertocavalcante/gvy/issues/822)) ([9bd61d3](https://github.com/albertocavalcante/gvy/commit/9bd61d3da3185785f2ed030dceaf20768ef0cbb7))
* **build:** add Buck2 as third build system for comparison ([#1036](https://github.com/albertocavalcante/gvy/issues/1036)) ([6f343fc](https://github.com/albertocavalcante/gvy/commit/6f343fc59413be4c2e53c5bd16eb2a319a263bd9))
* **build:** add JVM dependency management via jvmdeer ([#1040](https://github.com/albertocavalcante/gvy/issues/1040)) ([b59820b](https://github.com/albertocavalcante/gvy/commit/b59820babff5e0dada4d07119ef8ebc6857d4f4a))
* **build:** add Kotlin 2.3.0 toolchain for Buck2 ([#1039](https://github.com/albertocavalcante/gvy/issues/1039)) ([8c75212](https://github.com/albertocavalcante/gvy/commit/8c75212ceb770353bf57d9c20409649974278adc))
* **ci:** add claude auto-fix workflow for automated bug fixes ([#560](https://github.com/albertocavalcante/gvy/issues/560)) ([741de64](https://github.com/albertocavalcante/gvy/commit/741de649b10dd67419c119e7d24e23b4b972c8b5))
* **cli:** Migrate to Clikt with NO_COLOR support ([#470](https://github.com/albertocavalcante/gvy/issues/470)) ([00f0550](https://github.com/albertocavalcante/gvy/commit/00f0550583cfdd29cf835b73894628def32232de))
* **codeaction:** add SpaceBeforeOpeningBrace quick fix ([#752](https://github.com/albertocavalcante/gvy/issues/752)) ([9ba78ee](https://github.com/albertocavalcante/gvy/commit/9ba78eefad54ecf04d1c73eb65803f067fc8847b))
* **codeaction:** add UnnecessaryGString quick fix ([#784](https://github.com/albertocavalcante/gvy/issues/784)) ([5e9b45d](https://github.com/albertocavalcante/gvy/commit/5e9b45d9f7cd294a295b1ea3a3914f5a672183bb))
* **codenarc:** implement AST-aware diagnostic positioning (Phase 1 POC) ([#720](https://github.com/albertocavalcante/gvy/issues/720)) ([37b7202](https://github.com/albertocavalcante/gvy/commit/37b720201b016e1f83f6838ec06292c0e0814e75)), closes [#674](https://github.com/albertocavalcante/gvy/issues/674)
* **commands:** sync Claude/Gemini commands with .agent workflows ([#823](https://github.com/albertocavalcante/gvy/issues/823)) ([e903ad3](https://github.com/albertocavalcante/gvy/commit/e903ad3535b24afc0ee5ba2b231b1595a18d03c4))
* **completion:** add AST-based completion context detection ([#756](https://github.com/albertocavalcante/gvy/issues/756)) ([0a90cc0](https://github.com/albertocavalcante/gvy/commit/0a90cc0f4570799e544c2943a64236c97012fa7f)), closes [#657](https://github.com/albertocavalcante/gvy/issues/657)
* **completion:** add CompletionPriority for consistent sorting ([#1035](https://github.com/albertocavalcante/gvy/issues/1035)) ([194101b](https://github.com/albertocavalcante/gvy/commit/194101b5e95e904eb026b704e8300a43febbc8d7))
* **completion:** add fallback completions and deduplicate keywords ([#863](https://github.com/albertocavalcante/gvy/issues/863)) ([37450e8](https://github.com/albertocavalcante/gvy/commit/37450e842c77ed114563fbb354bc7ef761cbbb26)), closes [#854](https://github.com/albertocavalcante/gvy/issues/854) [#857](https://github.com/albertocavalcante/gvy/issues/857) [#859](https://github.com/albertocavalcante/gvy/issues/859)
* **config:** switch default engine to Core ([#531](https://github.com/albertocavalcante/gvy/issues/531)) ([#536](https://github.com/albertocavalcante/gvy/issues/536)) ([cc7621c](https://github.com/albertocavalcante/gvy/commit/cc7621c984fae55b85206498bbcb33c416be412d))
* **core:** expose declaration AST node in resolution API ([#529](https://github.com/albertocavalcante/gvy/issues/529)) ([#534](https://github.com/albertocavalcante/gvy/issues/534)) ([57f754c](https://github.com/albertocavalcante/gvy/commit/57f754c7413bfe8ab4bcf873732a3edcf733b06a))
* **core:** functionality for contextual completions ([#530](https://github.com/albertocavalcante/gvy/issues/530)) ([#535](https://github.com/albertocavalcante/gvy/issues/535)) ([99aba40](https://github.com/albertocavalcante/gvy/commit/99aba40e68cb795e6d0ef5adeea4fdaf685a370a))
* **definition:** enable cross-file resolution and enhance semantic model ([#702](https://github.com/albertocavalcante/gvy/issues/702)) ([be12443](https://github.com/albertocavalcante/gvy/commit/be124439db9a376141d5c08d82ec22a4617cba06))
* **deps:** add dependency tree view for VS Code ([#899](https://github.com/albertocavalcante/gvy/issues/899)) ([37b371e](https://github.com/albertocavalcante/gvy/commit/37b371e3ed02e72cf7303e2c06e7176f17494dcd))
* **diagnostics:** Add custom rules framework with analysis type classification ([#583](https://github.com/albertocavalcante/gvy/issues/583)) ([37ef294](https://github.com/albertocavalcante/gvy/commit/37ef294ed7dbcdd10c85751e6ef20dec3aa43967))
* **diagnostics:** add SARIF output format for check command ([#718](https://github.com/albertocavalcante/gvy/issues/718)) ([76eb189](https://github.com/albertocavalcante/gvy/commit/76eb1890cdb4403906f1c685356dbb7f7c1d24a7))
* **engine:** add parser engine adapter infrastructure ([#525](https://github.com/albertocavalcante/gvy/issues/525)) ([09a2a01](https://github.com/albertocavalcante/gvy/commit/09a2a018c002897dad219d290d50d75314243427))
* **engine:** implement CoreDefinitionService and CoreCompletionService ([#532](https://github.com/albertocavalcante/gvy/issues/532)) ([2d70f3b](https://github.com/albertocavalcante/gvy/commit/2d70f3b13347b18cc3290543f55198e113fd1e2e))
* **engine:** integrate OpenRewrite parser into LSP and Viz ([#626](https://github.com/albertocavalcante/gvy/issues/626)) ([5956e30](https://github.com/albertocavalcante/gvy/commit/5956e30cd7b0dd140d616d0b929d510ecde94e24))
* **errors:** surface JDK/Groovy compatibility errors to users ([#746](https://github.com/albertocavalcante/gvy/issues/746)) ([9e4da9a](https://github.com/albertocavalcante/gvy/commit/9e4da9a613b9c7aef00f96371054dda11933e65c))
* **ext:** auto-build local JAR in monorepo by default ([#484](https://github.com/albertocavalcante/gvy/issues/484)) ([4ffd31d](https://github.com/albertocavalcante/gvy/commit/4ffd31d4eae5383bb90201c1ac9fb07e72be8fbe))
* **extension:** add CodeLens provider for test Run|Debug buttons ([#735](https://github.com/albertocavalcante/gvy/issues/735)) ([7938f7b](https://github.com/albertocavalcante/gvy/commit/7938f7b164669affe1580869cd1710aed18a2612)), closes [#731](https://github.com/albertocavalcante/gvy/issues/731)
* **ext:** improve Java detection UX with jdk-utils and login shell fallback ([#488](https://github.com/albertocavalcante/gvy/issues/488)) ([02c5d3e](https://github.com/albertocavalcante/gvy/commit/02c5d3e01fa6950df839d1ec1a53359ea921bb76))
* **ext:** status bar excellence - smart visibility, menus, Language Status ([#490](https://github.com/albertocavalcante/gvy/issues/490)) ([9b4a67e](https://github.com/albertocavalcante/gvy/commit/9b4a67ed2bbaa1449c831d9b0579ba60077dc7a8))
* **gls:** implement textDocument/documentHighlight ([#474](https://github.com/albertocavalcante/gvy/issues/474)) ([713498b](https://github.com/albertocavalcante/gvy/commit/713498bbd04c905a953f03691b2597444d20f8d5))
* **gradle:** add toolchain provisioning error detection ([#679](https://github.com/albertocavalcante/gvy/issues/679)) ([ae764bb](https://github.com/albertocavalcante/gvy/commit/ae764bb0e311edc9bb1e9cd346f50f73877e7e1a))
* **gradle:** implement robust JDK compatibility and ship workflow ([#590](https://github.com/albertocavalcante/gvy/issues/590)) ([cab5e5e](https://github.com/albertocavalcante/gvy/commit/cab5e5e03cbf1bfdfcea5a60e67931c5b5af05cf))
* **groovy-common:** implement GroovyDoc parser ([#695](https://github.com/albertocavalcante/gvy/issues/695)) ([858f1f4](https://github.com/albertocavalcante/gvy/commit/858f1f45d8e5cadff14826ff4ee8980031c7398c))
* **groovy-jenkins:** Fix Library parsing with shebangs ([#506](https://github.com/albertocavalcante/gvy/issues/506)) ([bbee50a](https://github.com/albertocavalcante/gvy/commit/bbee50a476a5e55e28740029efb6211e1a154707))
* **groovyparser-core:** Add standalone Groovy parser library ([#517](https://github.com/albertocavalcante/gvy/issues/517)) ([4ebf769](https://github.com/albertocavalcante/gvy/commit/4ebf76958fd94f4dca9e37d8e610b31903985973))
* **hover:** phase 1 - groovydoc integration and inline tags ([#713](https://github.com/albertocavalcante/gvy/issues/713)) ([26ea879](https://github.com/albertocavalcante/gvy/commit/26ea87984909f6674e93810454335e44ecb9e7ae)), closes [#706](https://github.com/albertocavalcante/gvy/issues/706)
* **hover:** Phase 3 - visual hierarchy and documentation sections ([#734](https://github.com/albertocavalcante/gvy/issues/734)) ([7f4811d](https://github.com/albertocavalcante/gvy/commit/7f4811d5849d147e5ab0e69e7f7af7fa3e3f0bbe)), closes [#727](https://github.com/albertocavalcante/gvy/issues/727)
* **hover:** Phase 4 - Enhanced Hover Strategies ([#737](https://github.com/albertocavalcante/gvy/issues/737)) ([d8ccae3](https://github.com/albertocavalcante/gvy/commit/d8ccae3701c92e301954f0c604ba7918d1b09112)), closes [#728](https://github.com/albertocavalcante/gvy/issues/728)
* Implement E2E Testing Infrastructure for Jenkins Static Extractor ([#519](https://github.com/albertocavalcante/gvy/issues/519)) ([e4f0bae](https://github.com/albertocavalcante/gvy/commit/e4f0bae76e7a9858cc5c4015acfe3f4a0f4b3dce))
* improve codebase health and automate pipeline schema ([#612](https://github.com/albertocavalcante/gvy/issues/612)) ([bf55bcd](https://github.com/albertocavalcante/gvy/commit/bf55bcdfa5bfa2446dfd334d647013ee7caab310))
* improve error handling UX with polymorphic ErrorDetails ([#505](https://github.com/albertocavalcante/gvy/issues/505)) ([c2e4d4a](https://github.com/albertocavalcante/gvy/commit/c2e4d4a0336b08c1a0d25842fc1bd1a5836097c8))
* integrate JenkinsMetadataService and static metadata ([#523](https://github.com/albertocavalcante/gvy/issues/523)) ([4badcf4](https://github.com/albertocavalcante/gvy/commit/4badcf415e9fcefbbe7eb215f83f8fc2b0328254))
* **jenkins:** expand pipeline metadata with credentials, kubernetes, and workflow steps ([#595](https://github.com/albertocavalcante/gvy/issues/595)) ([96e77a8](https://github.com/albertocavalcante/gvy/commit/96e77a85f361b091d15c7c0697bbdc289c602d47))
* **jenkins:** implement context-aware declarative pipeline completions ([#603](https://github.com/albertocavalcante/gvy/issues/603)) ([1a3a86c](https://github.com/albertocavalcante/gvy/commit/1a3a86c1ce1aa21d5b707faff144484fc69674de))
* **jenkins:** implement stub generator for missing types ([#510](https://github.com/albertocavalcante/gvy/issues/510)) ([725e91d](https://github.com/albertocavalcante/gvy/commit/725e91d2e6d97e42a230cc20acd35c1d8b754692))
* **lsp:** add bounded workspace selection infrastructure ([#773](https://github.com/albertocavalcante/gvy/issues/773)) ([8510cff](https://github.com/albertocavalcante/gvy/commit/8510cffaed5610f23d67e68fc744529e02b49552)), closes [#743](https://github.com/albertocavalcante/gvy/issues/743)
* **lsp:** add configuration fingerprinting for cache coherency ([#771](https://github.com/albertocavalcante/gvy/issues/771)) ([fad2a3b](https://github.com/albertocavalcante/gvy/commit/fad2a3bc52b71ffd6b1988353f94ff2bcd42a7d1))
* **lsp:** add groovy/getBuildToolInfo request for build tool detection ([#719](https://github.com/albertocavalcante/gvy/issues/719)) ([7ada866](https://github.com/albertocavalcante/gvy/commit/7ada866b3da3809fe7ebc99827ba03ebdad3793c)), closes [#715](https://github.com/albertocavalcante/gvy/issues/715)
* **lsp:** add language engine abstraction layer ([#511](https://github.com/albertocavalcante/gvy/issues/511)) ([7ce3101](https://github.com/albertocavalcante/gvy/commit/7ce3101ad297c0c5feedcdacdafdd95131504833))
* **lsp:** add semantic token support for method calls ([#766](https://github.com/albertocavalcante/gvy/issues/766)) ([c3beda6](https://github.com/albertocavalcante/gvy/commit/c3beda6c526aaf4875e2e0660679264cf55aa791)), closes [#762](https://github.com/albertocavalcante/gvy/issues/762)
* **lsp:** add visual dimming for unused imports ([#789](https://github.com/albertocavalcante/gvy/issues/789)) ([343b2f7](https://github.com/albertocavalcante/gvy/commit/343b2f7d94be97c40e932ffa327d5dd8dcdd3316))
* **lsp:** AST Explorer & CodeLens Fixes ([#625](https://github.com/albertocavalcante/gvy/issues/625)) ([fc0bc2d](https://github.com/albertocavalcante/gvy/commit/fc0bc2d5eb0bc5ffbbcc70b3505d191e92ddf0e3))
* **lsp:** enhance parser fault tolerance and definition navigation precision ([#866](https://github.com/albertocavalcante/gvy/issues/866)) ([bfef840](https://github.com/albertocavalcante/gvy/commit/bfef840e82aa6e0720390ddc8251de6022a8502a))
* **lsp:** extend semantic tokens to all Groovy files ([#757](https://github.com/albertocavalcante/gvy/issues/757)) ([3b2b64a](https://github.com/albertocavalcante/gvy/commit/3b2b64a1fac4daa9260ded8f672e6040f29569e0))
* **lsp:** fix JNA warnings and improve build tool detection ([#739](https://github.com/albertocavalcante/gvy/issues/739)) ([0befdae](https://github.com/albertocavalcante/gvy/commit/0befdae427afe9d72df3960895ec32445bcbf0dd))
* **lsp:** Implement Advanced Type-Aware Signature Help ([#468](https://github.com/albertocavalcante/gvy/issues/468)) ([273c357](https://github.com/albertocavalcante/gvy/commit/273c357c39470347118273b652752873d621a924))
* **lsp:** Implement Call Hierarchy ([#565](https://github.com/albertocavalcante/gvy/issues/565)) ([e400e51](https://github.com/albertocavalcante/gvy/commit/e400e5132fa9765fa11e2b377a4f1c262d5dcf13))
* **lsp:** implement core Inlay Hints infrastructure ([#569](https://github.com/albertocavalcante/gvy/issues/569)) ([c604927](https://github.com/albertocavalcante/gvy/commit/c60492790fe9d283980c894b48807a78506f8ed5))
* **lsp:** implement folding range support ([#503](https://github.com/albertocavalcante/gvy/issues/503)) ([a6dcef2](https://github.com/albertocavalcante/gvy/commit/a6dcef2b2d99e3e21f716568b386bb694002f218))
* **lsp:** implement textDocument/implementation ([#413](https://github.com/albertocavalcante/gvy/issues/413)) ([#475](https://github.com/albertocavalcante/gvy/issues/475)) ([1fcff7e](https://github.com/albertocavalcante/gvy/commit/1fcff7ed1ba06345b317b9343aba3b38b1908de6))
* **lsp:** implement textDocument/signatureHelp ([#467](https://github.com/albertocavalcante/gvy/issues/467)) ([a543253](https://github.com/albertocavalcante/gvy/commit/a5432538317e1cbaa107726ded2fb365c39e48f4))
* **lsp:** implement transitive hierarchy support for implementation provider ([#477](https://github.com/albertocavalcante/gvy/issues/477)) ([694023d](https://github.com/albertocavalcante/gvy/commit/694023dc9c2ff863f83c6240e90b1492461747cb))
* **lsp:** improve GDK and classpath method resolution ([#829](https://github.com/albertocavalcante/gvy/issues/829)) ([63166fe](https://github.com/albertocavalcante/gvy/commit/63166fe09bbdb4746909d9bd269689dd57ea53de))
* **lsp:** integrate bounded workspace selection into CompilationOrchestrator ([#777](https://github.com/albertocavalcante/gvy/issues/777)) ([ac7d8b3](https://github.com/albertocavalcante/gvy/commit/ac7d8b359135d3f58d7ff1db70df4b83a5a331d2))
* **lsp:** integrate GroovySemanticTokenProvider into TextDocumentService ([#765](https://github.com/albertocavalcante/gvy/issues/765)) ([bf95991](https://github.com/albertocavalcante/gvy/commit/bf95991f86ca3f80a0339c7847863ac88662cab2)), closes [#761](https://github.com/albertocavalcante/gvy/issues/761)
* **lsp:** resolve cross-file inlay hints ([#574](https://github.com/albertocavalcante/gvy/issues/574)) ([9e63452](https://github.com/albertocavalcante/gvy/commit/9e634525cdf8f352b66e79ff0c746663af94f803))
* migrate logging to kotlin-logging for idiomatic Kotlin ([#831](https://github.com/albertocavalcante/gvy/issues/831)) ([270a3cb](https://github.com/albertocavalcante/gvy/commit/270a3cbc51f064cc98db40295cbd8c9703eacb57))
* **openrewrite:** add 17 new CodeNarc recipes (Waves 5-6) ([#675](https://github.com/albertocavalcante/gvy/issues/675)) ([91ec3b4](https://github.com/albertocavalcante/gvy/commit/91ec3b497f1e4b2047e2297997b921cc3c6ed326))
* **parser:** add ParseMode for isolated on-demand compilation ([#768](https://github.com/albertocavalcante/gvy/issues/768)) ([110c0ba](https://github.com/albertocavalcante/gvy/commit/110c0ba575bfb2e75ec614a9d944caf468dece59)), closes [#743](https://github.com/albertocavalcante/gvy/issues/743)
* **parser:** add parser/api module with common interfaces ([#558](https://github.com/albertocavalcante/gvy/issues/558)) ([d49f34a](https://github.com/albertocavalcante/gvy/commit/d49f34a5dd13d0d8fc4eabc84b5fe9fdf4f62966))
* **parser:** add TokenEditDistance for incremental parsing ([#754](https://github.com/albertocavalcante/gvy/issues/754)) ([9595f6e](https://github.com/albertocavalcante/gvy/commit/9595f6ebd040c90fa1227984501a252c1b9f30e8))
* **parser:** implement ParserProvider in native and core modules ([#559](https://github.com/albertocavalcante/gvy/issues/559)) ([e0bb7d0](https://github.com/albertocavalcante/gvy/commit/e0bb7d0fcabab8beda72151d2e80bd04f8946ccf))
* **reports:** create reports module with shared utilities ([#935](https://github.com/albertocavalcante/gvy/issues/935)) ([7e35f7e](https://github.com/albertocavalcante/gvy/commit/7e35f7e4bcc13561b7e937518b4c737d276b9f52))
* **reports:** create reports/coverage module and move jacoco parser ([#941](https://github.com/albertocavalcante/gvy/issues/941)) ([14bb402](https://github.com/albertocavalcante/gvy/commit/14bb402ac2217ee0aa0cb03f7fdab9e96e79a3ff))
* **reports:** create reports/results module with test result parsing ([#942](https://github.com/albertocavalcante/gvy/issues/942)) ([c994b6d](https://github.com/albertocavalcante/gvy/commit/c994b6d6d7b68bd8f8a59ce697e9e91e80105575))
* **rewrite-codenarc:** add openrewrite recipes for codenarc auto-fixes ([#667](https://github.com/albertocavalcante/gvy/issues/667)) ([323f1ac](https://github.com/albertocavalcante/gvy/commit/323f1ac4775ad661e5b1dd8e6fd20fdc1b10b1d4))
* **schemas:** create Wire protobuf module for type sharing ([#944](https://github.com/albertocavalcante/gvy/issues/944)) ([a30f84d](https://github.com/albertocavalcante/gvy/commit/a30f84d5577bd7333312335ed591d325fe26a67c))
* **semantics:** add DeclarationWalker for centralized block traversal and map key completion ([#839](https://github.com/albertocavalcante/gvy/issues/839)) ([916b5ee](https://github.com/albertocavalcante/gvy/commit/916b5eee68f2ab18f6ac8c2442b0708e7493d52c))
* **semantics:** add delegation resolution for implicit receivers ([#755](https://github.com/albertocavalcante/gvy/issues/755)) ([9062959](https://github.com/albertocavalcante/gvy/commit/9062959842372edd9604222b62edb16f70a7f1a5)), closes [#638](https://github.com/albertocavalcante/gvy/issues/638)
* **semantics:** add OpenRewrite adapter (Phase 5) ([#693](https://github.com/albertocavalcante/gvy/issues/693)) ([7b0f85b](https://github.com/albertocavalcante/gvy/commit/7b0f85b9219173435e11f4a839c6160c775f6d8b))
* **semantics:** complete Either-based calculator migration ([#705](https://github.com/albertocavalcante/gvy/issues/705)) ([8fb9f0f](https://github.com/albertocavalcante/gvy/commit/8fb9f0f7fc421c903ab0239bef066129f0205331))
* **semantics:** Full Cross-File Type Resolution ([#615](https://github.com/albertocavalcante/gvy/issues/615)) ([#659](https://github.com/albertocavalcante/gvy/issues/659)) ([c64a3be](https://github.com/albertocavalcante/gvy/commit/c64a3be3694be08f36bd5b8871ff7c251bcb5805))
* **semantics:** implement foundational types and LUB logic ([#634](https://github.com/albertocavalcante/gvy/issues/634)) ([795f32b](https://github.com/albertocavalcante/gvy/commit/795f32bca128fbf63318f8896bf3403ffa99a4a4))
* **semantics:** migrate Closure, List, Map, Elvis, Ternary calculators to Either ([#699](https://github.com/albertocavalcante/gvy/issues/699)) ([30ebcb6](https://github.com/albertocavalcante/gvy/commit/30ebcb648c2accfc50818695c7f7522779242ae3))
* **semantics:** Phase 4 - LSP Migration Infrastructure ([#648](https://github.com/albertocavalcante/gvy/issues/648)) ([32af67e](https://github.com/albertocavalcante/gvy/commit/32af67e099cfb8bc5dce3a15e3ab84916384c03e))
* **semantics:** Phase 5 - Complete type resolution migration ([#654](https://github.com/albertocavalcante/gvy/issues/654)) ([5da5f5e](https://github.com/albertocavalcante/gvy/commit/5da5f5e85251a155c183807abbe74c3382b9a7f3))
* **semantics:** Phase 6 - Either-based error handling foundation ([#686](https://github.com/albertocavalcante/gvy/issues/686)) ([d66f643](https://github.com/albertocavalcante/gvy/commit/d66f64367dd1249fc0245f767b971a76d5e4ed84))
* **semantics:** Phase 6 - Field & Method Resolution ([#655](https://github.com/albertocavalcante/gvy/issues/655)) ([1bff42f](https://github.com/albertocavalcante/gvy/commit/1bff42f842514e2facd2b2cd3c99c1cf2906785b))
* **semantics:** Phase 7 - DSL Parser Framework ([#694](https://github.com/albertocavalcante/gvy/issues/694)) ([79572ca](https://github.com/albertocavalcante/gvy/commit/79572cab82db0f80a84cda968e272e9456f51fb5))
* **semantics:** Phase 7 - Full Cross-File Type Resolution ([#615](https://github.com/albertocavalcante/gvy/issues/615)) ([c64a3be](https://github.com/albertocavalcante/gvy/commit/c64a3be3694be08f36bd5b8871ff7c251bcb5805))
* **semantics:** refactor calculators with idiomacy improvements ([#636](https://github.com/albertocavalcante/gvy/issues/636)) ([9e17b0b](https://github.com/albertocavalcante/gvy/commit/9e17b0ba5e3015873e7fb7dd35a834dbf97fcbeb))
* **semantics:** start Either-based calculator migration ([#698](https://github.com/albertocavalcante/gvy/issues/698)) ([a84fbb2](https://github.com/albertocavalcante/gvy/commit/a84fbb2debba4da79f1881d7909feb97fb9802ae))
* **semantics:** support method overload resolution in DelegationResolver ([#767](https://github.com/albertocavalcante/gvy/issues/767)) ([8f295c9](https://github.com/albertocavalcante/gvy/commit/8f295c9f444f3ddc2ecc9c870cd8d49baa06478c)), closes [#760](https://github.com/albertocavalcante/gvy/issues/760)
* server-driven status notifications with file counts ([#493](https://github.com/albertocavalcante/gvy/issues/493)) ([09acabb](https://github.com/albertocavalcante/gvy/commit/09acabb9a7175c58c916144308679d66ad81285a))
* **testing:** add coverage CodeLens and improve test UX ([#887](https://github.com/albertocavalcante/gvy/issues/887)) ([dd4c468](https://github.com/albertocavalcante/gvy/commit/dd4c468d10c68ea656b154fc30e122868a226264))
* **testing:** add Maven coverage support with JaCoCo ([#741](https://github.com/albertocavalcante/gvy/issues/741)) ([cb7bc66](https://github.com/albertocavalcante/gvy/commit/cb7bc66d9246b4b244162357737483899db945ad)), closes [#733](https://github.com/albertocavalcante/gvy/issues/733)
* **testing:** Create groovy-test-utils module for shared test infrastructure ([#797](https://github.com/albertocavalcante/gvy/issues/797)) ([8dc3012](https://github.com/albertocavalcante/gvy/commit/8dc301230a9a1eec1409cee4fbdff3cb36c9d1a4))
* **testing:** improve test runner with LSP CodeLens and result matching ([#908](https://github.com/albertocavalcante/gvy/issues/908)) ([861a393](https://github.com/albertocavalcante/gvy/commit/861a393d5d475b372a9ce33e7b8bcfa50c289b76))
* **testing:** LSP-centric test results and coverage parsing ([#884](https://github.com/albertocavalcante/gvy/issues/884)) ([b669d6d](https://github.com/albertocavalcante/gvy/commit/b669d6d0d8ef304004672d29794e1aa2bb808338))
* Unified LSP Implementation (Symbols, Definition, Completion) ([#526](https://github.com/albertocavalcante/gvy/issues/526)) ([2f83cc2](https://github.com/albertocavalcante/gvy/commit/2f83cc29247df460a00e50edac7aa9557b77566e))
* **viz:** desktop UI and UX overhaul ([#627](https://github.com/albertocavalcante/gvy/issues/627)) ([714b09f](https://github.com/albertocavalcante/gvy/commit/714b09fd550e9eacc206ee0a963ef69e42316c63))
* **viz:** Groovy AST Visualizer - Phase 1 (Compose Desktop) ([#602](https://github.com/albertocavalcante/gvy/issues/602)) ([750ea98](https://github.com/albertocavalcante/gvy/commit/750ea9805c0b77decfdb592cbed60baab104716a))
* **viz:** implement desktop app makefile ([#608](https://github.com/albertocavalcante/gvy/issues/608)) ([a83b27f](https://github.com/albertocavalcante/gvy/commit/a83b27f682312e65668c77033a6560b7f7e1378e))
* **vscode:** add project build JDK configuration ([#881](https://github.com/albertocavalcante/gvy/issues/881)) ([a2cd10b](https://github.com/albertocavalcante/gvy/commit/a2cd10b4812840308d7ff91b5ccb81f9aff66b49)), closes [#879](https://github.com/albertocavalcante/gvy/issues/879)
* **vscode:** improve Java toolchain error UX with smart actions ([#786](https://github.com/albertocavalcante/gvy/issues/786)) ([ed86d0e](https://github.com/albertocavalcante/gvy/commit/ed86d0e4d83d53c4331b8503d422c8af978197f1))
* **vscode:** improve JDK configuration UX with actionable warnings ([#824](https://github.com/albertocavalcante/gvy/issues/824)) ([c9471cf](https://github.com/albertocavalcante/gvy/commit/c9471cf776088645f216cf11d583d0b2437b9431))
* **workflow:** add /solve workflow ([#541](https://github.com/albertocavalcante/gvy/issues/541)) ([fb5a844](https://github.com/albertocavalcante/gvy/commit/fb5a84439b52425a397f279832d6f638359b2a79))


### Bug Fixes

* add pre-flight JDK/Gradle compatibility check ([#501](https://github.com/albertocavalcante/gvy/issues/501)) ([8e2f04a](https://github.com/albertocavalcante/gvy/commit/8e2f04ad9c98877cc13b24c7071fe3f3eecf1ce9))
* **agent/pr:** improve scope validation and add multi-provider AI support ([#939](https://github.com/albertocavalcante/gvy/issues/939)) ([84205ab](https://github.com/albertocavalcante/gvy/commit/84205ab10def1356f3c47a875d14d929cd43688a))
* **bsp:** address TooGenericExceptionCaught and complexity violations ([#940](https://github.com/albertocavalcante/gvy/issues/940)) ([232f2e9](https://github.com/albertocavalcante/gvy/commit/232f2e9799cf9bdab9c7913cedfed53247f5fa22)), closes [#926](https://github.com/albertocavalcante/gvy/issues/926)
* **build:** exclude Ktor/kotlinx-serialization from shadowJar minimize ([#570](https://github.com/albertocavalcante/gvy/issues/570)) ([71a6663](https://github.com/albertocavalcante/gvy/commit/71a6663ae80698b5595801206348f04465e52fc5))
* **ci:** correct working directory in extension nightly workflow ([#791](https://github.com/albertocavalcante/gvy/issues/791)) ([5074491](https://github.com/albertocavalcante/gvy/commit/5074491a197db915582be986d372357bd0b83076))
* **ci:** drop reserved GITHUB_TOKEN secret in Claude workflows ([#1061](https://github.com/albertocavalcante/gvy/issues/1061)) ([bbd7626](https://github.com/albertocavalcante/gvy/commit/bbd76264d18b21a101a918add0a2bde666f7ff7f))
* **ci:** output proper json in failure summary ([#1000](https://github.com/albertocavalcante/gvy/issues/1000)) ([2e91f34](https://github.com/albertocavalcante/gvy/commit/2e91f3411b62edd2873c8672c56f25b2ecad3c9b))
* **ci:** skip JDK 17 on Windows ARM in release smoke tests ([#462](https://github.com/albertocavalcante/gvy/issues/462)) ([4fbb7c8](https://github.com/albertocavalcante/gvy/commit/4fbb7c8a17f3a6d057bcfb579582d6ebc8eb5d4d))
* **codenarc:** reduce Jenkins diagnostic noise by 90% ([#495](https://github.com/albertocavalcante/gvy/issues/495)) ([7deb777](https://github.com/albertocavalcante/gvy/commit/7deb77792ecf3b8a35199b91bd796d769328e15b))
* **compilation:** compile the open buffer when a request beats didOpen ([#1078](https://github.com/albertocavalcante/gvy/issues/1078)) ([f06366e](https://github.com/albertocavalcante/gvy/commit/f06366ea11ca5feb57ee5adde0ccb74e435f1db2))
* **completion:** avoid duplicate static import prefix ([#853](https://github.com/albertocavalcante/gvy/issues/853)) ([22c54df](https://github.com/albertocavalcante/gvy/commit/22c54df1963a3dee1c0b517c649d0b378717ba22))
* **completion:** refine import completions ([#573](https://github.com/albertocavalcante/gvy/issues/573)) ([1fd5aa4](https://github.com/albertocavalcante/gvy/commit/1fd5aa4bfa1c153e732249c9dc91f90daf176032))
* **completion:** resilient fallback and dedupe ([#860](https://github.com/albertocavalcante/gvy/issues/860)) ([3aa5938](https://github.com/albertocavalcante/gvy/commit/3aa59382d42ff092126be3b0856b6a98104d9bc4))
* **copybara:** keep the mirrored package.json valid JSON ([#1075](https://github.com/albertocavalcante/gvy/issues/1075)) ([ce259b2](https://github.com/albertocavalcante/gvy/commit/ce259b2d4889b724eed07f7b369c574f4030a9bb))
* Default to latest LSP release, auto-detect monorepo builds ([#476](https://github.com/albertocavalcante/gvy/issues/476)) ([3ff40e0](https://github.com/albertocavalcante/gvy/commit/3ff40e0757caacda64bf4e17aab6bf2b7cd45765))
* **definition:** resolve cross-file classes via ensureCompiled on-demand ([#711](https://github.com/albertocavalcante/gvy/issues/711)) ([72d935f](https://github.com/albertocavalcante/gvy/commit/72d935f7bd0f8c75d1a913ec2c6ea3abad1c2760))
* **definition:** resolve static method calls on class names ([#1034](https://github.com/albertocavalcante/gvy/issues/1034)) ([2bf331f](https://github.com/albertocavalcante/gvy/commit/2bf331fb3792cce6ea5f70d4586fa9047ded5c7c)), closes [#813](https://github.com/albertocavalcante/gvy/issues/813)
* **deps:** replace deprecated Aether ServiceLocator ([#606](https://github.com/albertocavalcante/gvy/issues/606)) ([9d41322](https://github.com/albertocavalcante/gvy/commit/9d413225fd7934cc4d832e1c65a2c4e25e895756))
* **deps:** update dependency ch.qos.logback:logback-classic to v1.5.24 ([#692](https://github.com/albertocavalcante/gvy/issues/692)) ([c34e45e](https://github.com/albertocavalcante/gvy/commit/c34e45ebf29eb496f4845c93942a4eb6a20744bb))
* **deps:** update dependency ch.qos.logback:logback-classic to v1.5.25 ([#979](https://github.com/albertocavalcante/gvy/issues/979)) ([828a83b](https://github.com/albertocavalcante/gvy/commit/828a83b21a3cd126ef0780a32550c314160c2ab5))
* **deps:** update dependency com.github.ajalt.clikt:clikt to v5.1.0 ([#1002](https://github.com/albertocavalcante/gvy/issues/1002)) ([da9bc11](https://github.com/albertocavalcante/gvy/commit/da9bc11cbdd18bed679d652fbb8c6607d48a6c51))
* **deps:** update dependency com.github.javaparser:javaparser-core to v3.28.0 ([#792](https://github.com/albertocavalcante/gvy/issues/792)) ([7d78308](https://github.com/albertocavalcante/gvy/commit/7d783085b3b49e18483d6f394105dd87ed7db12c))
* **deps:** update dependency io.github.oshai:kotlin-logging-jvm to v7.0.14 ([#846](https://github.com/albertocavalcante/gvy/issues/846)) ([bb7adaf](https://github.com/albertocavalcante/gvy/commit/bb7adafc72e0f8e0d8bc8b31b6ed8fb7bd3adb3d))
* **deps:** update dependency org.openrewrite:rewrite-groovy to v8.70.3 ([#507](https://github.com/albertocavalcante/gvy/issues/507)) ([faa6cda](https://github.com/albertocavalcante/gvy/commit/faa6cdacefc0f96d3a8eb1959901f7c948c974d2))
* **deps:** update dependency org.openrewrite:rewrite-groovy to v8.70.4 ([#527](https://github.com/albertocavalcante/gvy/issues/527)) ([9b4ffa3](https://github.com/albertocavalcante/gvy/commit/9b4ffa37b2eb62ddd0f1f348c3bed0adae6101b7))
* **deps:** update dependency org.openrewrite:rewrite-java-17 to v8.71.0 ([#708](https://github.com/albertocavalcante/gvy/issues/708)) ([36bf442](https://github.com/albertocavalcante/gvy/commit/36bf442d2caa25f693dd084c04a3e46c19a7a3ef))
* **deps:** update dependency org.ow2.asm:asm to v9.9.1 ([#847](https://github.com/albertocavalcante/gvy/issues/847)) ([6ccb84f](https://github.com/albertocavalcante/gvy/commit/6ccb84ff10b9e08fd8bcaf5953db4063f8733c92))
* **deps:** update gradle-tooling-api to 9.8.2 ([#1006](https://github.com/albertocavalcante/gvy/issues/1006)) ([924c7cc](https://github.com/albertocavalcante/gvy/commit/924c7cce59a63ddcd577faabf4e93d69fbe6acae))
* **deps:** update junit-framework monorepo to v6.0.2 ([#684](https://github.com/albertocavalcante/gvy/issues/684)) ([4c35c46](https://github.com/albertocavalcante/gvy/commit/4c35c464eed7acfd7b486ae34524b02a6e702a78))
* **deps:** update wire to v5.5.0 ([#852](https://github.com/albertocavalcante/gvy/issues/852)) ([796703a](https://github.com/albertocavalcante/gvy/commit/796703afb9f7523fdc1eef838550743bf52f402c))
* **diagnostics:** detect .class literals in constructor arguments as used imports ([#837](https://github.com/albertocavalcante/gvy/issues/837)) ([a0aef0c](https://github.com/albertocavalcante/gvy/commit/a0aef0cd70f5f432d8d0abad61c8bb055749039a))
* **diagnostics:** propagate cancellations and guard spock paths ([#593](https://github.com/albertocavalcante/gvy/issues/593)) ([fbad349](https://github.com/albertocavalcante/gvy/commit/fbad349e6dfa308e2d9a2bdffc1cb48f0a19af18))
* **diagnostics:** register diagnostic jobs before starting them ([#1062](https://github.com/albertocavalcante/gvy/issues/1062)) ([683f9af](https://github.com/albertocavalcante/gvy/commit/683f9af1b99b3375a6f39127469a94937b69d238))
* **docs:** restore docs pages and upgrade to Starlight 0.42 / Astro 7 ([#1051](https://github.com/albertocavalcante/gvy/issues/1051)) ([f2a4369](https://github.com/albertocavalcante/gvy/commit/f2a436978dbfc9baf319c8b3a87971ccdd6b6633))
* **docs:** upgrade Starlight for array social config ([#1050](https://github.com/albertocavalcante/gvy/issues/1050)) ([498909b](https://github.com/albertocavalcante/gvy/commit/498909b698c723963e798dc6ebacb2860dea5325))
* **docs:** upgrade Starlight to 0.34+ for array social config ([498909b](https://github.com/albertocavalcante/gvy/commit/498909b698c723963e798dc6ebacb2860dea5325))
* **docs:** use bun instead of npm for docs build ([#1049](https://github.com/albertocavalcante/gvy/issues/1049)) ([61a2947](https://github.com/albertocavalcante/gvy/commit/61a294728dfeee0b3db7ce50c06ed13dede1d85b))
* **e2e:** resolve flaky nightly build tests ([#1041](https://github.com/albertocavalcante/gvy/issues/1041)) ([6f1888b](https://github.com/albertocavalcante/gvy/commit/6f1888b4c87af55a3a13579ce4cd0e627e7089f0))
* **e2e:** resolve three failing e2e tests ([#888](https://github.com/albertocavalcante/gvy/issues/888)) ([68d3822](https://github.com/albertocavalcante/gvy/commit/68d38228dd4dcb503e48c52fcb582814d4c32e39))
* **e2e:** update server status check to use health/quiescent fields ([#502](https://github.com/albertocavalcante/gvy/issues/502)) ([7c40ccf](https://github.com/albertocavalcante/gvy/commit/7c40ccfb79d41ba46af4947aebeb43f018e3e776))
* **errors:** propagate Gradle resolution failures to client with actionable UI ([#750](https://github.com/albertocavalcante/gvy/issues/750)) ([fcaa0d4](https://github.com/albertocavalcante/gvy/commit/fcaa0d447020fd0ed088a9194ee19cb9a8c8c467))
* **ext:** package gls.jar in VSIX and migrate to pnpm ([#479](https://github.com/albertocavalcante/gvy/issues/479)) ([e943afd](https://github.com/albertocavalcante/gvy/commit/e943afd380dbf6c2aea1062761aa9004ec49f0df))
* **ext:** use --no-dependencies flag for vsce package with pnpm ([#487](https://github.com/albertocavalcante/gvy/issues/487)) ([c38317f](https://github.com/albertocavalcante/gvy/commit/c38317ff77b6e9c05bf559aa81961b582e56b9eb))
* **gdk:** resolve real parameter names from source JARs ([#832](https://github.com/albertocavalcante/gvy/issues/832)) ([454aad9](https://github.com/albertocavalcante/gvy/commit/454aad9d46a0629f02e8902bc3a92b0f67467c12)), closes [#830](https://github.com/albertocavalcante/gvy/issues/830)
* **groovy-common:** implement cache eviction for lineBreakCache ([#946](https://github.com/albertocavalcante/gvy/issues/946)) ([e76f459](https://github.com/albertocavalcante/gvy/commit/e76f459101edce53a092d3f6ea3615c8b9d37fce)), closes [#920](https://github.com/albertocavalcante/gvy/issues/920)
* **groovy-common:** remove deprecated GroovyDocParser in favor of Groovydoc ([#850](https://github.com/albertocavalcante/gvy/issues/850)) ([f41cb54](https://github.com/albertocavalcante/gvy/commit/f41cb548160f000c883b18865ff5e260ef7a7368))
* **groovyparser-core:** resolve thread-safety and singleton issues ([#522](https://github.com/albertocavalcante/gvy/issues/522)) ([bde7a96](https://github.com/albertocavalcante/gvy/commit/bde7a9639779da494fcc946f0c89fb7359737d0c))
* **indexer:** encode SCIP method signatures ([#1053](https://github.com/albertocavalcante/gvy/issues/1053)) ([a2dcf32](https://github.com/albertocavalcante/gvy/commit/a2dcf322bca5a0ca7b48ba6b4dc92a993356ff61))
* **inlayhints:** prevent ClassNotFoundException for invalid type names ([#783](https://github.com/albertocavalcante/gvy/issues/783)) ([61bfe22](https://github.com/albertocavalcante/gvy/commit/61bfe22e8ebfcbca55272d27b8ef7626d5925437))
* **inlay:** prevent NPE in parameter hint scoring ([#1045](https://github.com/albertocavalcante/gvy/issues/1045)) ([b4fcc5e](https://github.com/albertocavalcante/gvy/commit/b4fcc5e4858420d530e23559dc0de841ff62a849))
* **jenkins:** extract step names from bytecode for deterministic resolution ([#840](https://github.com/albertocavalcante/gvy/issues/840)) ([9b89963](https://github.com/albertocavalcante/gvy/commit/9b89963e0e91cc8470e72ce0b938fb4ae3902bda)), closes [#834](https://github.com/albertocavalcante/gvy/issues/834)
* **jenkins:** implement resilient navigation for global variables ([#793](https://github.com/albertocavalcante/gvy/issues/793)) ([0b6e2ef](https://github.com/albertocavalcante/gvy/commit/0b6e2ef93817a26b6873ce6410a7b3f2ff830112)), closes [#742](https://github.com/albertocavalcante/gvy/issues/742)
* **jenkins:** remove redundant identical conditional branches ([#611](https://github.com/albertocavalcante/gvy/issues/611)) ([44e03c2](https://github.com/albertocavalcante/gvy/commit/44e03c235f320537db6fc4f4943e459abb00b805))
* **jenkins:** remove redundant identical conditional branches in registerStaticMetadata ([44e03c2](https://github.com/albertocavalcante/gvy/commit/44e03c235f320537db6fc4f4943e459abb00b805))
* **lint:** resolve detekt issues blocking CI ([#795](https://github.com/albertocavalcante/gvy/issues/795)) ([11b66a0](https://github.com/albertocavalcante/gvy/commit/11b66a070bdc3ffa2192ea26c070cc42c7abaa1a))
* **lint:** resolve detekt quick-wins and line length violations ([#916](https://github.com/albertocavalcante/gvy/issues/916)) ([ba3db72](https://github.com/albertocavalcante/gvy/commit/ba3db722fe6d679c2e12c4689b19df59a3d9f20b))
* **lsp:** address concurrency, caching, and generics parsing issues ([#661](https://github.com/albertocavalcante/gvy/issues/661)) ([cb77535](https://github.com/albertocavalcante/gvy/commit/cb775352face5a083c616c3f526fcb26398697ff)), closes [#8](https://github.com/albertocavalcante/gvy/issues/8)
* **lsp:** address PR [#878](https://github.com/albertocavalcante/gvy/issues/878) review comments and critical bugs ([#883](https://github.com/albertocavalcante/gvy/issues/883)) ([4aedf1a](https://github.com/albertocavalcante/gvy/commit/4aedf1ad04515bba6b141c1912f6c22a59a15448))
* **lsp:** address unused import dimming review feedback ([#819](https://github.com/albertocavalcante/gvy/issues/819)) ([f1683ae](https://github.com/albertocavalcante/gvy/commit/f1683ae314029b5a1c1e360a8336531a500c3f5c))
* **lsp:** avoid workspace source fanout in on-demand compile ([#744](https://github.com/albertocavalcante/gvy/issues/744)) ([5d8cda4](https://github.com/albertocavalcante/gvy/commit/5d8cda4c43241fb090dcffbb502b66ea1d297dd5))
* **lsp:** comprehensive fixes for completion context, definition ranges, and semantic tokens ([#876](https://github.com/albertocavalcante/gvy/issues/876)) ([e25e0d8](https://github.com/albertocavalcante/gvy/commit/e25e0d85eb6e11dd301ccf22704fcba463f8d137))
* **lsp:** correct range end column calculation for LSP spec compliance ([#653](https://github.com/albertocavalcante/gvy/issues/653)) ([fdb63c9](https://github.com/albertocavalcante/gvy/commit/fdb63c93e613729855305fc4bb428a88257f39f9))
* **lsp:** ensure all documents compiled before skipping definition wait ([#810](https://github.com/albertocavalcante/gvy/issues/810)) ([baf90fc](https://github.com/albertocavalcante/gvy/commit/baf90fc952e10814e42a86a4e74c29a0af5b042b))
* **lsp:** ensure deterministic iteration order in DependencyGraph ([#930](https://github.com/albertocavalcante/gvy/issues/930)) ([9d03afb](https://github.com/albertocavalcante/gvy/commit/9d03afb4e87f421af9cbeb185b567bf0d272e941))
* **lsp:** fix map variable completion showing keywords instead of methods ([#656](https://github.com/albertocavalcante/gvy/issues/656)) ([568fd76](https://github.com/albertocavalcante/gvy/commit/568fd76c1cd4de99565e6336d6a32d843d690c5f)), closes [#642](https://github.com/albertocavalcante/gvy/issues/642)
* **lsp:** handle untitled URI scheme gracefully ([#751](https://github.com/albertocavalcante/gvy/issues/751)) ([b79cfc5](https://github.com/albertocavalcante/gvy/commit/b79cfc577c5d6698382cd57374d2b4fee517d6eb))
* **lsp:** improve AST node resolution for nested method calls ([#471](https://github.com/albertocavalcante/gvy/issues/471)) ([89800d2](https://github.com/albertocavalcante/gvy/commit/89800d214a34c23134649ae55240dcb61d80945c))
* **lsp:** improve hover and inlay hints ([#582](https://github.com/albertocavalcante/gvy/issues/582)) ([fe061ca](https://github.com/albertocavalcante/gvy/commit/fe061caacea1ca9f4be93496cfd62261d5ef09fd))
* **lsp:** resolve compilation errors and warnings in tests ([#658](https://github.com/albertocavalcante/gvy/issues/658)) ([d948937](https://github.com/albertocavalcante/gvy/commit/d9489373fb4478c5eb0bb0fb6a1711e1fb33d910))
* **lsp:** resolve cross-file definition race condition ([#794](https://github.com/albertocavalcante/gvy/issues/794)) ([c87c272](https://github.com/albertocavalcante/gvy/commit/c87c272fbf7cf1d1987831d4ec97074f42005c29)), closes [#749](https://github.com/albertocavalcante/gvy/issues/749)
* **lsp:** resolve Kotlin compiler warnings in groovy-lsp module ([#838](https://github.com/albertocavalcante/gvy/issues/838)) ([30cbe9e](https://github.com/albertocavalcante/gvy/commit/30cbe9eccd72ec69659f369548efbafbb7f69aca))
* **lsp:** resolve Kotlin compiler warnings in test files ([#842](https://github.com/albertocavalcante/gvy/issues/842)) ([c1cfdde](https://github.com/albertocavalcante/gvy/commit/c1cfddeb4216915d199a470211836115183143d1))
* **lsp:** scope Jenkins options completions ([#580](https://github.com/albertocavalcante/gvy/issues/580)) ([ed473d2](https://github.com/albertocavalcante/gvy/commit/ed473d2654cf5ef8ca681501d2dd826172a7571d))
* **lsp:** test execution for external files and diagnostic positioning ([#666](https://github.com/albertocavalcante/gvy/issues/666)) ([c8cdda3](https://github.com/albertocavalcante/gvy/commit/c8cdda327ab6b8069c2c405b86159fe5fb4cfb1c))
* **lsp:** unify output channels to fix status bar logs command ([#504](https://github.com/albertocavalcante/gvy/issues/504)) ([6a78933](https://github.com/albertocavalcante/gvy/commit/6a78933813bacdcfa263448b06243834941090e2))
* **lsp:** use fully-qualified name for global class resolution ([#710](https://github.com/albertocavalcante/gvy/issues/710)) ([8245c7a](https://github.com/albertocavalcante/gvy/commit/8245c7a3ca92ddc331766b765cb60b683f3b1d7e))
* **make:** track client package.json changes for smart install ([#489](https://github.com/albertocavalcante/gvy/issues/489)) ([56f1ad8](https://github.com/albertocavalcante/gvy/commit/56f1ad81d39dd4e5d255c70a11cf0d1e48d1ea7c))
* **meta:** correct repository coordinates to albertocavalcante/gvy ([#911](https://github.com/albertocavalcante/gvy/issues/911)) ([a863a7b](https://github.com/albertocavalcante/gvy/commit/a863a7ba9b5828e4a73ced66ec0acad8b2b4fdfb))
* **parser-core:** unblock lintFix by addressing detekt violations ([#600](https://github.com/albertocavalcante/gvy/issues/600)) ([c76a472](https://github.com/albertocavalcante/gvy/commit/c76a472162390d4edbdd8948e312e25337d243f4))
* **parser/native:** add visitor coverage for missing expression types ([#989](https://github.com/albertocavalcante/gvy/issues/989)) ([11919ee](https://github.com/albertocavalcante/gvy/commit/11919eecbc40e03c8ae1d87942a858c7b028cd26)), closes [#983](https://github.com/albertocavalcante/gvy/issues/983)
* **parser/native:** correct expression coverage test failures ([#993](https://github.com/albertocavalcante/gvy/issues/993)) ([76d9d9e](https://github.com/albertocavalcante/gvy/commit/76d9d9ea00284b343ca196f296508712e91bebc3))
* **parser:** add TransformFilteringClassLoader to prevent NoClassDefFoundError ([#494](https://github.com/albertocavalcante/gvy/issues/494)) ([e3b2027](https://github.com/albertocavalcante/gvy/commit/e3b20275ee22712e1053edb5f25b7bd6182e6d37))
* **parser:** disable global AST transformations to prevent NoClassDefFoundError ([#491](https://github.com/albertocavalcante/gvy/issues/491)) ([b2b93c8](https://github.com/albertocavalcante/gvy/commit/b2b93c805761ece290c6a6333280c7073696816b))
* **parser:** handle NoClassDefFoundError in Symbol.Class.from() ([#787](https://github.com/albertocavalcante/gvy/issues/787)) ([123714f](https://github.com/albertocavalcante/gvy/commit/123714fe97eb63523c2cf42e1979aa5d5ebc6bce))
* **parser:** implement PackageNode visitation in native parser ([#610](https://github.com/albertocavalcante/gvy/issues/610)) ([8a5436b](https://github.com/albertocavalcante/gvy/commit/8a5436b1426ffc0af29d27496c20f958ccf18d7e))
* **parser:** resolve same-named variables by scope ([#835](https://github.com/albertocavalcante/gvy/issues/835)) ([621078b](https://github.com/albertocavalcante/gvy/commit/621078bc333e02a7c63e61e9190ec914938cd922))
* **pr:** add resilient diff retrieval with fallback strategies ([#1015](https://github.com/albertocavalcante/gvy/issues/1015)) ([64e5808](https://github.com/albertocavalcante/gvy/commit/64e58083ec7ea42c84a74b17d1c1d1ab08d1f11d))
* **release:** count v0.5.0 changes from v0.4.8 and title the PR with its version ([#1087](https://github.com/albertocavalcante/gvy/issues/1087)) ([839604c](https://github.com/albertocavalcante/gvy/commit/839604cc81773eae6e10e269086e50e2894cceb0))
* resolve Kotlin compiler warnings across modules ([#848](https://github.com/albertocavalcante/gvy/issues/848)) ([e0b9518](https://github.com/albertocavalcante/gvy/commit/e0b95188aa9ae249dfb2c836044d5cfb66a03aac))
* **resources:** prevent resource leaks in processes, streams, and caches ([#917](https://github.com/albertocavalcante/gvy/issues/917)) ([6ee02bb](https://github.com/albertocavalcante/gvy/commit/6ee02bb45e08c2d5bcc07f812b163b36a24c9bb7))
* **rewrite-codenarc:** address detekt violations ([#928](https://github.com/albertocavalcante/gvy/issues/928)) ([6d21345](https://github.com/albertocavalcante/gvy/commit/6d2134512d885d29093f4ee597f97ac909876540)), closes [#924](https://github.com/albertocavalcante/gvy/issues/924)
* **sarif:** use local variables for delegated property smart casts ([#722](https://github.com/albertocavalcante/gvy/issues/722)) ([d42507e](https://github.com/albertocavalcante/gvy/commit/d42507ee1320bb865db6e151b41dd3ff4fccd58b))
* **scripts:** add OOM resilience and smart diff compression to pr.py ([#1032](https://github.com/albertocavalcante/gvy/issues/1032)) ([0ca58f7](https://github.com/albertocavalcante/gvy/commit/0ca58f7c20f23472823cf1394c76c17119ccff9d))
* **scripts:** prevent OOM crashes on large PR diffs with auto-detection ([#1017](https://github.com/albertocavalcante/gvy/issues/1017)) ([958c6dd](https://github.com/albertocavalcante/gvy/commit/958c6ddb585e7b33a2f65db053285b6834e0c985))
* **scripts:** validate prompt size and clarify oom guidance ([#1027](https://github.com/albertocavalcante/gvy/issues/1027)) ([cee67b1](https://github.com/albertocavalcante/gvy/commit/cee67b12c6b83ac3f8b2a4065c09f47de43322e4))
* **security:** mitigate command injection in Claude workflow ([#1043](https://github.com/albertocavalcante/gvy/issues/1043)) ([d0a5d5d](https://github.com/albertocavalcante/gvy/commit/d0a5d5d664757af04f996e0b2f13c2b86443f53a))
* **semantic-tokens:** improve syntax highlighting with theme mappings and receiver tokenization ([#872](https://github.com/albertocavalcante/gvy/issues/872)) ([77b3f2c](https://github.com/albertocavalcante/gvy/commit/77b3f2c9f1cd7553469ec5b3bf642a63f1fdb925))
* **semantics/core:** add LRU eviction to TypeLub ancestor cache ([#932](https://github.com/albertocavalcante/gvy/issues/932)) ([42b6609](https://github.com/albertocavalcante/gvy/commit/42b660990c3bb41383559be420fd5941a7ab11da))
* **semantics/native:** use weakhashmap for context cache to prevent memory leaks ([#933](https://github.com/albertocavalcante/gvy/issues/933)) ([7212094](https://github.com/albertocavalcante/gvy/commit/72120940c8b57f4afd4e1853df5ff449755e56d7))
* **semantics:** correct method declaration semantic token positions ([#778](https://github.com/albertocavalcante/gvy/issues/778)) ([8c87e97](https://github.com/albertocavalcante/gvy/commit/8c87e972e2caf4ae7ecd4bb8919a3a1ebf96ecb3)), closes [#769](https://github.com/albertocavalcante/gvy/issues/769)
* **semantics:** handle generic types with/without spaces in method declarations ([#968](https://github.com/albertocavalcante/gvy/issues/968)) ([c062584](https://github.com/albertocavalcante/gvy/commit/c06258434614204f5e68c451705ad739042367c2))
* **semantics:** implement cache eviction for ReflectionAccess caches ([#947](https://github.com/albertocavalcante/gvy/issues/947)) ([fb02a48](https://github.com/albertocavalcante/gvy/commit/fb02a48c15045bde448da974df95648f357a59cf)), closes [#921](https://github.com/albertocavalcante/gvy/issues/921)
* **semantics:** make GroovySemanticDB consistent under concurrency ([#1071](https://github.com/albertocavalcante/gvy/issues/1071)) ([2b58fe0](https://github.com/albertocavalcante/gvy/commit/2b58fe04c816e1cd44ceea3598308b27a127e918))
* **semantics:** start method name search from declaration column ([#972](https://github.com/albertocavalcante/gvy/issues/972)) ([04a20f8](https://github.com/albertocavalcante/gvy/commit/04a20f80740a25de010cc136f96df400fd9d1cc0))
* support closure parameters in document highlight ([#478](https://github.com/albertocavalcante/gvy/issues/478)) ([67635b1](https://github.com/albertocavalcante/gvy/commit/67635b183acc86175087070d9a1152216d912cf1))
* **test:** add missing workspacemanager import in testdiscoveryprovidertest ([#971](https://github.com/albertocavalcante/gvy/issues/971)) ([5981ee3](https://github.com/albertocavalcante/gvy/commit/5981ee335648a9a40dcc2f3fc950df4b9ecdeff5))
* **test:** handle ProgramResult in MainTest captureOutput ([#725](https://github.com/albertocavalcante/gvy/issues/725)) ([e725a75](https://github.com/albertocavalcante/gvy/commit/e725a75456680bfdc5a7017321401fa09e87d26e))
* **testing:** improve test execution UX and add Maven support ([#717](https://github.com/albertocavalcante/gvy/issues/717)) ([cbd401f](https://github.com/albertocavalcante/gvy/commit/cbd401f2b07ec19c132645bc8d4ec82abd3f0ff4))
* **test:** resolve race condition in SynchronizingTestLanguageClient ([#472](https://github.com/albertocavalcante/gvy/issues/472)) ([e85fe5e](https://github.com/albertocavalcante/gvy/commit/e85fe5eda639277133cdb8dbb2fb450e41026898))
* **thread-safety:** prevent race conditions in semantic DB and caches ([#915](https://github.com/albertocavalcante/gvy/issues/915)) ([8125fff](https://github.com/albertocavalcante/gvy/commit/8125fff104a2dd6dd09a06c10d34bde6d04ecc83))
* use correct spotless task and robust monorepo detection ([c3a6985](https://github.com/albertocavalcante/gvy/commit/c3a6985b2f64600ab116b5ed03f2fab040ce5e92))
* use correct spotless task name in make jar ([#485](https://github.com/albertocavalcante/gvy/issues/485)) ([c3a6985](https://github.com/albertocavalcante/gvy/commit/c3a6985b2f64600ab116b5ed03f2fab040ce5e92))
* **vscode:** address code review issues and improve resilience ([#960](https://github.com/albertocavalcante/gvy/issues/960)) ([680d7fa](https://github.com/albertocavalcante/gvy/commit/680d7fa438cb7e1817e3fbfc8e19e95caf93d313))
* **vscode:** address PR[#786](https://github.com/albertocavalcante/gvy/issues/786) review feedback ([#821](https://github.com/albertocavalcante/gvy/issues/821)) ([6668df3](https://github.com/albertocavalcante/gvy/commit/6668df3d68a53696c31a0e8d4f3b5d29cf029a74))
* **vscode:** eliminate explicit any usage and improve type safety ([#977](https://github.com/albertocavalcante/gvy/issues/977)) ([196eb07](https://github.com/albertocavalcante/gvy/commit/196eb07e8d9ec4e8ff0276a6fbec4ddabf6ee87e))
* **vscode:** improve JDK config UX clarity and add tests ([#828](https://github.com/albertocavalcante/gvy/issues/828)) ([26fc5d4](https://github.com/albertocavalcante/gvy/commit/26fc5d4c14e60665d8b36df29a93d83e699d84bd))
* **vscode:** port the extension correctness audit onto [#1063](https://github.com/albertocavalcante/gvy/issues/1063) ([#1076](https://github.com/albertocavalcante/gvy/issues/1076)) ([c8c353b](https://github.com/albertocavalcante/gvy/commit/c8c353be531eacd1df96aa343d83c0bb5717667f))
* **vscode:** secure test execution and pin server artifacts ([#1063](https://github.com/albertocavalcante/gvy/issues/1063)) ([13b291a](https://github.com/albertocavalcante/gvy/commit/13b291ac3cb03357362681651e1b7253c4dbfdcc))
* **vscode:** use actual class line for test suite gutter icon position ([#970](https://github.com/albertocavalcante/gvy/issues/970)) ([97d4af3](https://github.com/albertocavalcante/gvy/commit/97d4af361f0bb7450598e54084cb04fa55ba8841))
* **workflow:** add language specification to commit format code block ([#542](https://github.com/albertocavalcante/gvy/issues/542)) ([1943e17](https://github.com/albertocavalcante/gvy/commit/1943e1731634073102dd8c11e8981f795f5c41ba))
* **workflows:** address review feedback from pr [#823](https://github.com/albertocavalcante/gvy/issues/823) ([#973](https://github.com/albertocavalcante/gvy/issues/973)) ([d716084](https://github.com/albertocavalcante/gvy/commit/d7160842e49478e37595cc1a5dd9c99e9f8d254f))


### Performance Improvements

* **algorithms:** optimize hot path lookups with caching and binary search ([#919](https://github.com/albertocavalcante/gvy/issues/919)) ([ec787bf](https://github.com/albertocavalcante/gvy/commit/ec787bfb57dfd4b076f64a1117c8f46dbf32a8ac))
* **data-structures:** optimize caches, add determinism, reduce allocations ([#918](https://github.com/albertocavalcante/gvy/issues/918)) ([1bc6271](https://github.com/albertocavalcante/gvy/commit/1bc62711358742f7df66db30c8388207c93f1b48))

## [0.4.8](https://github.com/albertocavalcante/groovy-devtools/compare/v0.4.7...v0.4.8) (2025-12-27)

### Features

- add cross-platform smoke tests and simplify JAR naming
  ([#400](https://github.com/albertocavalcante/groovy-devtools/issues/400))
  ([6da4140](https://github.com/albertocavalcante/groovy-devtools/commit/6da41407fafeb293448d28d29e6392e1e895cc12))
- gate GDSL execution behind config flag ([#390](https://github.com/albertocavalcante/groovy-devtools/issues/390))
  ([1dc3d46](https://github.com/albertocavalcante/groovy-devtools/commit/1dc3d46a545d6f96cddb8021bc71f8d8ed7aee3e))
- gate release on smoke tests and add SLSA provenance attestation
  ([#403](https://github.com/albertocavalcante/groovy-devtools/issues/403))
  ([83f8923](https://github.com/albertocavalcante/groovy-devtools/commit/83f892309702a1d22ebd6573a3774d3876945e49))
- **jenkins:** deterministic vars ordering ([#434](https://github.com/albertocavalcante/groovy-devtools/issues/434))
  ([8dac781](https://github.com/albertocavalcante/groovy-devtools/commit/8dac7815d3bacb2beaa5c2fcb0099a70e3592137))
- **jenkins:** stabilize metadata ordering ([#439](https://github.com/albertocavalcante/groovy-devtools/issues/439))
  ([097ce1d](https://github.com/albertocavalcante/groovy-devtools/commit/097ce1d2db58f9f9f44924e88003b0dc6a760f2a))
- **lsp:** add classpath indexer ([#442](https://github.com/albertocavalcante/groovy-devtools/issues/442))
  ([7b97419](https://github.com/albertocavalcante/groovy-devtools/commit/7b9741907498420c71280dc4133202af13f85e9c))
- **lsp:** add Groovy version resolution ([#406](https://github.com/albertocavalcante/groovy-devtools/issues/406))
  ([a370a5b](https://github.com/albertocavalcante/groovy-devtools/commit/a370a5b068f50a43b100784f794df8513e2cd730))
- **lsp:** add worker handshake protocol ([#409](https://github.com/albertocavalcante/groovy-devtools/issues/409))
  ([72b9b8b](https://github.com/albertocavalcante/groovy-devtools/commit/72b9b8bbe28f44ec86471fdcdd54f6a351b6756b))
- **lsp:** add worker router ([#416](https://github.com/albertocavalcante/groovy-devtools/issues/416))
  ([7ceb8fb](https://github.com/albertocavalcante/groovy-devtools/commit/7ceb8fb1aca0c59fda150a3c01e5d0f240b09a7c))
- **lsp:** allow configurable worker descriptors
  ([#428](https://github.com/albertocavalcante/groovy-devtools/issues/428))
  ([47e1b2b](https://github.com/albertocavalcante/groovy-devtools/commit/47e1b2b91eaad8bcbaa257eadf1e8c5f43b5c0e5))
- **lsp:** clear caches on worker switch ([#424](https://github.com/albertocavalcante/groovy-devtools/issues/424))
  ([11e255d](https://github.com/albertocavalcante/groovy-devtools/commit/11e255dd6c132b796332a818f79b1aed08a017fe))
- **lsp:** route parsing via worker sessions ([#423](https://github.com/albertocavalcante/groovy-devtools/issues/423))
  ([5baa28b](https://github.com/albertocavalcante/groovy-devtools/commit/5baa28bc3fc24b74a5774f1fd940dfe85c458ece))
- **lsp:** select worker during startup ([#419](https://github.com/albertocavalcante/groovy-devtools/issues/419))
  ([b0a1d04](https://github.com/albertocavalcante/groovy-devtools/commit/b0a1d045f729404f932ef62571ef5666ba8a4334))
- **lsp:** select workers by version range ([#411](https://github.com/albertocavalcante/groovy-devtools/issues/411))
  ([331844b](https://github.com/albertocavalcante/groovy-devtools/commit/331844b9e70ea7a2e50239c2412bc3406c364e4f))
- **lsp:** stabilize classpath completions ([#438](https://github.com/albertocavalcante/groovy-devtools/issues/438))
  ([567cfae](https://github.com/albertocavalcante/groovy-devtools/commit/567cfae1025d9ebb7cf48e3ea032211bae3f9206))
- migrate to lefthook ([#398](https://github.com/albertocavalcante/groovy-devtools/issues/398))
  ([b04c600](https://github.com/albertocavalcante/groovy-devtools/commit/b04c600d784c1f9236be596b5ecf550206b793e5))
- **parser:** add AST query parser ([#447](https://github.com/albertocavalcante/groovy-devtools/issues/447))
  ([5e643cf](https://github.com/albertocavalcante/groovy-devtools/commit/5e643cf8d9c582c4e0c5ea005e334ac13508f704))
- **parser:** track AST children ([#446](https://github.com/albertocavalcante/groovy-devtools/issues/446))
  ([1bb917b](https://github.com/albertocavalcante/groovy-devtools/commit/1bb917beb671869fe49dd11d24888082e0326098))
- **tests:** add enhanced E2E scenarios for references, rename, and completion
  ([#429](https://github.com/albertocavalcante/groovy-devtools/issues/429))
  ([578c5da](https://github.com/albertocavalcante/groovy-devtools/commit/578c5da9f522d70d2690ce4471d767126bb96831))

### Bug Fixes

- add version number to release-please PR titles
  ([#399](https://github.com/albertocavalcante/groovy-devtools/issues/399))
  ([0aa853e](https://github.com/albertocavalcante/groovy-devtools/commit/0aa853e433483e404b782f73f247b4a1c1853c8c))
- **ci:** align nightly jar name ([#452](https://github.com/albertocavalcante/groovy-devtools/issues/452))
  ([e8dfad7](https://github.com/albertocavalcante/groovy-devtools/commit/e8dfad7f63d760257c22ccf072a9773b23c63b34))
- **ci:** harden GitHub Actions against ref injection attacks
  ([#435](https://github.com/albertocavalcante/groovy-devtools/issues/435))
  ([82cf1d6](https://github.com/albertocavalcante/groovy-devtools/commit/82cf1d662cf0bb00c0bde41ac909a4ccb2609719))
- **ci:** rebuild shadow jar for verification ([#450](https://github.com/albertocavalcante/groovy-devtools/issues/450))
  ([2429402](https://github.com/albertocavalcante/groovy-devtools/commit/2429402966f194de89267ef14d85b4701e1d58db))
- **deps:** update dependency org.openrewrite:rewrite-groovy to v8.70.1
  ([#394](https://github.com/albertocavalcante/groovy-devtools/issues/394))
  ([deedfab](https://github.com/albertocavalcante/groovy-devtools/commit/deedfab1ad489139b52a83b4a1caefb260624132))
- **deps:** update dependency org.openrewrite:rewrite-groovy to v8.70.2
  ([#402](https://github.com/albertocavalcante/groovy-devtools/issues/402))
  ([d0241d4](https://github.com/albertocavalcante/groovy-devtools/commit/d0241d4bfb92fa22d046a85fb2d163affb7332d0))
- log CancellationException at `DEBUG` level in DiagnosticsService
  ([#451](https://github.com/albertocavalcante/groovy-devtools/issues/451))
  ([014b83f](https://github.com/albertocavalcante/groovy-devtools/commit/014b83f71df20b29f8dc42f2603ffe9d3d14e737))
- narrow editors server ignore ([#391](https://github.com/albertocavalcante/groovy-devtools/issues/391))
  ([ff01ada](https://github.com/albertocavalcante/groovy-devtools/commit/ff01adaa8be3d318215ed0a1125df5d766a7f311))
- prevent zip slip in source jar extraction ([#381](https://github.com/albertocavalcante/groovy-devtools/issues/381))
  ([760020d](https://github.com/albertocavalcante/groovy-devtools/commit/760020dfd493d42ebe3a70093f6fbecaba4c6413))

## [0.4.7](https://github.com/albertocavalcante/groovy-devtools/compare/v0.4.6...v0.4.7) (2025-12-26)

### Features

- centralized release script and pinned actions
  ([#358](https://github.com/albertocavalcante/groovy-devtools/issues/358))
  ([6dbcfc3](https://github.com/albertocavalcante/groovy-devtools/commit/6dbcfc3cc07beddc039d6918637a22012c8fd0a1))

### Bug Fixes

- enable groovy/status readiness notifications ([#369](https://github.com/albertocavalcante/groovy-devtools/issues/369))
  ([40755ec](https://github.com/albertocavalcante/groovy-devtools/commit/40755ec8961d23e15de71a82a3ab5f22b97b93a7))
- **infra:** use single-string format for copybara add_header
  ([#354](https://github.com/albertocavalcante/groovy-devtools/issues/354))
  ([9715e46](https://github.com/albertocavalcante/groovy-devtools/commit/9715e463c417753c3eadad1f335f96c1e7d8da5d))

## [0.4.6](https://github.com/albertocavalcante/groovy-devtools/compare/v0.4.5...v0.4.6) (2025-12-26)

### Features

- **ci:** allow manual trigger for mirror workflow
  ([#330](https://github.com/albertocavalcante/groovy-devtools/issues/330))
  ([662c275](https://github.com/albertocavalcante/groovy-devtools/commit/662c275417e6ff673b8a9df08ff6aad24368558b))
- **ci:** default to GitHub-hosted runners in nightly/release workflows
  ([#321](https://github.com/albertocavalcante/groovy-devtools/issues/321))
  ([3ce956b](https://github.com/albertocavalcante/groovy-devtools/commit/3ce956bb327a6fb68b2040bfc10da5c668c5135f))
- implement groovy/status notification for server readiness
  ([#315](https://github.com/albertocavalcante/groovy-devtools/issues/315))
  ([ff5df51](https://github.com/albertocavalcante/groovy-devtools/commit/ff5df5183a42a118655985c08ef5dbbc86239cba)),
  closes [#314](https://github.com/albertocavalcante/groovy-devtools/issues/314)
- integrate vscode-groovy extension into monorepo
  ([6309756](https://github.com/albertocavalcante/groovy-devtools/commit/63097566621be0225d59e3706cebaa51546a483a))
- integrate vscode-groovy extension into monorepo
  ([#325](https://github.com/albertocavalcante/groovy-devtools/issues/325))
  ([3757e89](https://github.com/albertocavalcante/groovy-devtools/commit/3757e891ce598a9290c1266ed63416426079c80f))
- **release:** Final Polish (Manifest, Config, Homebrew)
  ([#352](https://github.com/albertocavalcante/groovy-devtools/issues/352))
  ([ac1fe4b](https://github.com/albertocavalcante/groovy-devtools/commit/ac1fe4ba87ba2f76bc468b6e50675894ac3dd7f8))
- Unified Release Model & Groovy DevTools Brand
  ([#350](https://github.com/albertocavalcante/groovy-devtools/issues/350))
  ([f7d657e](https://github.com/albertocavalcante/groovy-devtools/commit/f7d657e0f2c47082dc92a542a161a2207c8b61ff))
- unified release model + gvy extension rebrand
  ([#347](https://github.com/albertocavalcante/groovy-devtools/issues/347))
  ([57c4136](https://github.com/albertocavalcante/groovy-devtools/commit/57c4136d85168674574f681ad7dc3cdb839f9442))

### Bug Fixes

- add null checks in LSPToolService methods
  ([4cf9f46](https://github.com/albertocavalcante/groovy-devtools/commit/4cf9f4691973fa72d3bdaf66a4ac4f92a20dd0f4))
- address bug and critical code smells ([#318](https://github.com/albertocavalcante/groovy-devtools/issues/318))
  ([7615ce7](https://github.com/albertocavalcante/groovy-devtools/commit/7615ce7b51a2cb7f452f5a04b88379d44c4ac34f))
- **ci:** update copybara-action to v1.2.5 ([#329](https://github.com/albertocavalcante/groovy-devtools/issues/329))
  ([a9a7777](https://github.com/albertocavalcante/groovy-devtools/commit/a9a777716838f0768828bbf30312f80e97636f02))
- **ci:** use correct input 'custom_config' for copybara action
  ([#332](https://github.com/albertocavalcante/groovy-devtools/issues/332))
  ([1d68455](https://github.com/albertocavalcante/groovy-devtools/commit/1d68455aaf5420a24a8b69dec30d5c25201371dd))
- **ci:** use pattern matching for OS detection in release workflow
  ([#324](https://github.com/albertocavalcante/groovy-devtools/issues/324))
  ([adaa260](https://github.com/albertocavalcante/groovy-devtools/commit/adaa260e4c089eaf5e2c5cd76cf79da27bdc0f50))
- **copybara:** preserve Closes/Fixes and add read-only warning
  ([#335](https://github.com/albertocavalcante/groovy-devtools/issues/335))
  ([b5b28ab](https://github.com/albertocavalcante/groovy-devtools/commit/b5b28ab4a710324d3f2099141d3dba6114358daa))
- correct VSIX path in release workflow
  ([e5d9079](https://github.com/albertocavalcante/groovy-devtools/commit/e5d907975d69234f2e564b8b483d4ba324dce222))
- improve branch coverage accuracy
  ([755b42e](https://github.com/albertocavalcante/groovy-devtools/commit/755b42e017856825494adb8321e6b8193d9df528))
- include resources/ in vscodeignore allowlist
  ([705b66d](https://github.com/albertocavalcante/groovy-devtools/commit/705b66d9879c198da636d47912bd59e634543128))
- **infra:** use SSH URL for copybara destination
  ([#333](https://github.com/albertocavalcante/groovy-devtools/issues/333))
  ([6808c89](https://github.com/albertocavalcante/groovy-devtools/commit/6808c893d74ec69962ff6643fc405942a6f9ecfa))
- make KernelExecutor a functional interface ([#323](https://github.com/albertocavalcante/groovy-devtools/issues/323))
  ([67df06b](https://github.com/albertocavalcante/groovy-devtools/commit/67df06ba0081d0f3b4a63100ccc35b8f4012e5df))
- make SpockGenerator tests platform-agnostic
  ([426b557](https://github.com/albertocavalcante/groovy-devtools/commit/426b557d1f9927a11d0af797e7f49dc809dbbe40))
- merge nested if statements in CompletionProvider
  ([#322](https://github.com/albertocavalcante/groovy-devtools/issues/322))
  ([7936259](https://github.com/albertocavalcante/groovy-devtools/commit/7936259ec2d7617999c3a0f028b063bad3a848b5))
- reset regex lastIndex in CoverageService to avoid skipping matches
  ([d236f8f](https://github.com/albertocavalcante/groovy-devtools/commit/d236f8f69eb983b7c31a4a051c1fc8424a5e0579))
- resolve automated review findings
  ([c9967b5](https://github.com/albertocavalcante/groovy-devtools/commit/c9967b5293c20038308af52b28dd1558e6f91564))
- resolve lint errors in AI features and tests
  ([27905e9](https://github.com/albertocavalcante/groovy-devtools/commit/27905e94f785f3306d2db088019f2c76cc23fe94))
- **security:** add tag validation to prevent script injection
  ([#336](https://github.com/albertocavalcante/groovy-devtools/issues/336))
  ([ff87914](https://github.com/albertocavalcante/groovy-devtools/commit/ff8791414d3305d99bb82902c1d4d60a229e14d2))
- **security:** address workflow security vulnerabilities
  ([#317](https://github.com/albertocavalcante/groovy-devtools/issues/317))
  ([b3dd802](https://github.com/albertocavalcante/groovy-devtools/commit/b3dd802b8eb9a0a799164d89324b317ef6eb85c7))
- **test:** correct CoverageService relative path and resolve TS2349
  ([8b0bfe9](https://github.com/albertocavalcante/groovy-devtools/commit/8b0bfe9e7514c7a6979e58a1045113311baef5dc))
- **test:** simplify CoverageService file mocks to be unconditional
  ([3353871](https://github.com/albertocavalcante/groovy-devtools/commit/3353871f9d36cb6b736e05b511bfc6bd05fd0c57))
- **test:** use default import for proxyquire to resolve TS2349
  ([4192c25](https://github.com/albertocavalcante/groovy-devtools/commit/4192c257cc1e094f9ee3dd0ef35830fecbde47e3))
- **test:** use noCallThru() in CoverageService test to force vscode mocking
  ([4919f44](https://github.com/albertocavalcante/groovy-devtools/commit/4919f442fa47e1aff51821d1f33cbcdff6306ff3))
- **test:** use sinon.match for paths in CoverageService test to support Windows
  ([7265429](https://github.com/albertocavalcante/groovy-devtools/commit/7265429e2bcd4c8800db60a4f1ebdb8439592cca))

## [0.4.5](https://github.com/albertocavalcante/groovy-lsp/compare/v0.4.4...v0.4.5) (2025-12-24)

### Features

- **e2e:** add typed support for custom @JsonRequest methods
  ([#313](https://github.com/albertocavalcante/groovy-lsp/issues/313))
  ([0ab8129](https://github.com/albertocavalcante/groovy-lsp/commit/0ab8129c473a772a43f29b46e37aafcc31101a43))

### Bug Fixes

- robust classloader isolation and test discovery fixes
  ([#311](https://github.com/albertocavalcante/groovy-lsp/issues/311))
  ([f5d442b](https://github.com/albertocavalcante/groovy-lsp/commit/f5d442b69eebf5dd954984e4a013f9da80c97864))

## [0.4.4](https://github.com/albertocavalcante/groovy-lsp/compare/v0.4.3...v0.4.4) (2025-12-24)

### Features

- add /review workflow for PR review and feedback ([#297](https://github.com/albertocavalcante/groovy-lsp/issues/297))
  ([5a6ba37](https://github.com/albertocavalcante/groovy-lsp/commit/5a6ba372a15e9c0f594391034c55c8bcc600b311))
- Codebase Health Improvements (Batch 1) ([#308](https://github.com/albertocavalcante/groovy-lsp/issues/308))
  ([2b8ad1c](https://github.com/albertocavalcante/groovy-lsp/commit/2b8ad1c3c71af9642d5b4d6133f7e87d42c9ef54))
- Improve Kotlin LSP Installation Script ([#309](https://github.com/albertocavalcante/groovy-lsp/issues/309))
  ([2f3d01b](https://github.com/albertocavalcante/groovy-lsp/commit/2f3d01b2fe6b4e0f5aa5f0703040eff8b3a6832f))
- **lsp:** AST-based property completions for Jenkins globals
  ([#289](https://github.com/albertocavalcante/groovy-lsp/issues/289))
  ([bec8ad7](https://github.com/albertocavalcante/groovy-lsp/commit/bec8ad7e88ec211d7c46c1de5101a38fa3c86af9))
- **lsp:** intelligent parameter sorting and enrichment expansion
  ([#287](https://github.com/albertocavalcante/groovy-lsp/issues/287))
  ([8dea56d](https://github.com/albertocavalcante/groovy-lsp/commit/8dea56d21e407f3af377416c849eba51d32d481c))
- setup cross-platform /next slash command ([#302](https://github.com/albertocavalcante/groovy-lsp/issues/302))
  ([b561030](https://github.com/albertocavalcante/groovy-lsp/commit/b561030ea538c96c417c6ec01192a8c132ec5b7c))
- Type Inference Improvements ([#307](https://github.com/albertocavalcante/groovy-lsp/issues/307))
  ([74f1cd2](https://github.com/albertocavalcante/groovy-lsp/commit/74f1cd2c203f3cce5aaf6e36be9f5650d91ca928))

### Bug Fixes

- **ci:** enable e2e tests on PRs ([#299](https://github.com/albertocavalcante/groovy-lsp/issues/299))
  ([2495ab8](https://github.com/albertocavalcante/groovy-lsp/commit/2495ab831d4d94e325a9413daef16b44a08379a4))
- **ci:** remove invalid predicate-quantifier from paths-filter
  ([#298](https://github.com/albertocavalcante/groovy-lsp/issues/298))
  ([81f259e](https://github.com/albertocavalcante/groovy-lsp/commit/81f259e74d2ed2751b479ee3a578f584c94f8558))
- **e2e:** handle null objects in ScenarioContext assertions
  ([#300](https://github.com/albertocavalcante/groovy-lsp/issues/300))
  ([2914af8](https://github.com/albertocavalcante/groovy-lsp/commit/2914af8c19863dbcc127443cfae09c3ce1e25bb4))
- explicit gradle toolchain configuration and build health improvements
  ([#301](https://github.com/albertocavalcante/groovy-lsp/issues/301))
  ([60c78c1](https://github.com/albertocavalcante/groovy-lsp/commit/60c78c19a17c130356e1a3a19167029f4f047621))
- **groovy-jenkins:** Deep Merging, Lazy Resolution & Cleanup
  ([#306](https://github.com/albertocavalcante/groovy-lsp/issues/306))
  ([fa21fff](https://github.com/albertocavalcante/groovy-lsp/commit/fa21fffb985af710c2ac45e48465b33f851ab984))
- remove unused variables and imports ([#296](https://github.com/albertocavalcante/groovy-lsp/issues/296))
  ([46ffb39](https://github.com/albertocavalcante/groovy-lsp/commit/46ffb398354953155f802dd75fe9cefd22622e71))

## [0.4.3](https://github.com/albertocavalcante/groovy-lsp/compare/v0.4.2...v0.4.3) (2025-12-22)

### Features

- **jenkins:** integrate enrichment metadata into LSP providers
  ([#284](https://github.com/albertocavalcante/groovy-lsp/issues/284))
  ([3a70470](https://github.com/albertocavalcante/groovy-lsp/commit/3a70470126b00752ef9211859190dc95d89e2115))
- **lsp:** smart parameter snippets with type-aware templates
  ([#286](https://github.com/albertocavalcante/groovy-lsp/issues/286))
  ([72e8c1b](https://github.com/albertocavalcante/groovy-lsp/commit/72e8c1bfe7f3743b58e0117cb7bde2b3eff69c40))

## [0.4.2](https://github.com/albertocavalcante/groovy-lsp/compare/v0.4.1...v0.4.2) (2025-12-22)

### Features

- add groovy-testing module and refactor test runner architecture
  ([#281](https://github.com/albertocavalcante/groovy-lsp/issues/281))
  ([de38199](https://github.com/albertocavalcante/groovy-lsp/commit/de38199cdd956b2a7049971304b7c7450c0075aa))
- Add JUnit 5 Support ([#282](https://github.com/albertocavalcante/groovy-lsp/issues/282))
  ([ac4ebd1](https://github.com/albertocavalcante/groovy-lsp/commit/ac4ebd1bc3c9723af1ab1d812d46829d20c5b635))
- add Test Runner LSP support for Spock specifications
  ([#279](https://github.com/albertocavalcante/groovy-lsp/issues/279))
  ([a091015](https://github.com/albertocavalcante/groovy-lsp/commit/a091015532944c4bb60ed6ab45d6617d02d5d680))
- **junit4:** implement JUnit 4 support ([#283](https://github.com/albertocavalcante/groovy-lsp/issues/283))
  ([3280397](https://github.com/albertocavalcante/groovy-lsp/commit/32803976fddc827f0a240a56bb813c41a3589151))

## [0.4.1](https://github.com/albertocavalcante/groovy-lsp/compare/v0.4.0...v0.4.1) (2025-12-21)

### Features

- add Jenkins enrichment metadata ([#266](https://github.com/albertocavalcante/groovy-lsp/issues/266))
  ([0ee5206](https://github.com/albertocavalcante/groovy-lsp/commit/0ee5206d59edab2c91c9785e7b7313da9ab8628e))
- add Jenkins GDSL extractor tooling ([#265](https://github.com/albertocavalcante/groovy-lsp/issues/265))
  ([9a69ef1](https://github.com/albertocavalcante/groovy-lsp/commit/9a69ef106a11a67fbb2e5ae8b98ddc5eb21280cb))
- add Jenkins IntelliSense architecture and TDD foundation
  ([#257](https://github.com/albertocavalcante/groovy-lsp/issues/257))
  ([f09a68a](https://github.com/albertocavalcante/groovy-lsp/commit/f09a68abf8f71eaace4954aaf2e23948d2fcae72))
- add Jenkins metadata foundation data structures (PR [#1](https://github.com/albertocavalcante/groovy-lsp/issues/1))
  ([#263](https://github.com/albertocavalcante/groovy-lsp/issues/263))
  ([109bcf2](https://github.com/albertocavalcante/groovy-lsp/commit/109bcf23bffc45a15762ada029649e854d103b99))
- improve Jenkins GDSL extraction and add E2E tests ([#261](https://github.com/albertocavalcante/groovy-lsp/issues/261))
  ([88101ea](https://github.com/albertocavalcante/groovy-lsp/commit/88101eabad661c764ad0ad5a838671294826eece))
- **jupyter:** add groovy-jupyter kernel module (Phase 1A)
  ([#262](https://github.com/albertocavalcante/groovy-lsp/issues/262))
  ([9498405](https://github.com/albertocavalcante/groovy-lsp/commit/949840560abbc992fe532ddeac36e4122dee6748))
- **jupyter:** add kernel packaging and installation script
  ([#274](https://github.com/albertocavalcante/groovy-lsp/issues/274))
  ([541af98](https://github.com/albertocavalcante/groovy-lsp/commit/541af983f52fbbb622a25765f39773f759fca9e3))
- **jupyter:** implement Connection and Heartbeat handlers (Phase 1B.2)
  ([#268](https://github.com/albertocavalcante/groovy-lsp/issues/268))
  ([3a6d7b7](https://github.com/albertocavalcante/groovy-lsp/commit/3a6d7b7bf6eae582ab8993791ba72b6b0f5f0a65))
- **jupyter:** implement ExecuteHandler and StreamPublisher (Phase 1B.4)
  ([#270](https://github.com/albertocavalcante/groovy-lsp/issues/270))
  ([882ee07](https://github.com/albertocavalcante/groovy-lsp/commit/882ee074c14eb1d419490bf81aff53bdc1faf17f))
- **jupyter:** implement KernelInfoHandler and StatusPublisher (Phase 1B.3)
  ([#269](https://github.com/albertocavalcante/groovy-lsp/issues/269))
  ([9d76e07](https://github.com/albertocavalcante/groovy-lsp/commit/9d76e07ba6002c506846d62388cfd217cf850180))
- **jupyter:** implement KernelServer and ShutdownHandler
  ([#271](https://github.com/albertocavalcante/groovy-lsp/issues/271))
  ([04acd6c](https://github.com/albertocavalcante/groovy-lsp/commit/04acd6c1168db52682cd69eeae06bcb414703c75))
- **jupyter:** implement message dispatch in KernelServer
  ([#273](https://github.com/albertocavalcante/groovy-lsp/issues/273))
  ([ae03ce4](https://github.com/albertocavalcante/groovy-lsp/commit/ae03ce43fd59349c4944feda524e4a49e8dbc5ba))
- **jupyter:** implement Wire Protocol for ZMQ messages (Phase 1B.1)
  ([#267](https://github.com/albertocavalcante/groovy-lsp/issues/267))
  ([9c6fb72](https://github.com/albertocavalcante/groovy-lsp/commit/9c6fb729609da7b17a0b99b2a0259d0e5109822b))
- **lsp:** add groovy/discoverTests custom method for Spock test discovery
  ([#277](https://github.com/albertocavalcante/groovy-lsp/issues/277))
  ([5ffa1e5](https://github.com/albertocavalcante/groovy-lsp/commit/5ffa1e5e33989467bde98bf7af1e0caef7a5fe80))

### Bug Fixes

- add Apache Ivy dependency for Grape/Grab support in Jupyter kernel
  ([#276](https://github.com/albertocavalcante/groovy-lsp/issues/276))
  ([14c6d8e](https://github.com/albertocavalcante/groovy-lsp/commit/14c6d8e58b01b4a19faaebb7aa9c22d1e235cf79))
- **deps:** update dependency ch.qos.logback:logback-classic to v1.5.23
  ([#278](https://github.com/albertocavalcante/groovy-lsp/issues/278))
  ([a49cf92](https://github.com/albertocavalcante/groovy-lsp/commit/a49cf9280f5ce07b4f167cee4fe093a4dc80e0a0))

## [0.4.0](https://github.com/albertocavalcante/groovy-lsp/compare/v0.3.4...v0.4.0) (2025-12-21)

### ⚠ BREAKING CHANGES

- implement v0.4.0 P1 features - workspace indexing, library sources, auto-import, and config watching
  ([#256](https://github.com/albertocavalcante/groovy-lsp/issues/256))

### Features

- add BSP client support for Bazel, sbt, and Mill ([#253](https://github.com/albertocavalcante/groovy-lsp/issues/253))
  ([b584cad](https://github.com/albertocavalcante/groovy-lsp/commit/b584cad231f7bd28850e89dcbfbe945fda21b441))
- add comprehensive test monitoring infrastructure ([#251](https://github.com/albertocavalcante/groovy-lsp/issues/251))
  ([13bf442](https://github.com/albertocavalcante/groovy-lsp/commit/13bf4424d46498bffda6825dd22a86fbdb2aa12a))
- add Gradle build strategy configuration and BSP integration docs
  ([#254](https://github.com/albertocavalcante/groovy-lsp/issues/254))
  ([74e8733](https://github.com/albertocavalcante/groovy-lsp/commit/74e8733cd5fa0b0c40ef0240533d42a449ae5fce))
- **ci:** add local-macos runner support and auto-setup script
  ([#247](https://github.com/albertocavalcante/groovy-lsp/issues/247))
  ([ce34339](https://github.com/albertocavalcante/groovy-lsp/commit/ce343390d7ad88100612bb77647968c9ac00b73e))
- **ci:** add runner specs display in job summary ([#246](https://github.com/albertocavalcante/groovy-lsp/issues/246))
  ([7c34415](https://github.com/albertocavalcante/groovy-lsp/commit/7c34415c910b25308b408ce052761e7494d2d7d5))
- **common:** add groovy-common module with shared functional utilities
  ([#207](https://github.com/albertocavalcante/groovy-lsp/issues/207))
  ([8a5e14e](https://github.com/albertocavalcante/groovy-lsp/commit/8a5e14e00e82892af758b7ea006310b9001a7725))
- implement v0.4.0 P1 features - workspace indexing, library sources, auto-import, and config watching
  ([#256](https://github.com/albertocavalcante/groovy-lsp/issues/256))
  ([4ae7ad0](https://github.com/albertocavalcante/groovy-lsp/commit/4ae7ad040379ab9eafa550fa85f6dd4c1e3c960d))
- **infra:** add runner image selection and fix region validation
  ([#240](https://github.com/albertocavalcante/groovy-lsp/issues/240))
  ([dffaeb5](https://github.com/albertocavalcante/groovy-lsp/commit/dffaeb58c8c7d649013be920965ccad667deb9c3))
- **infra:** Enhance runner infrastructure with auto-cleanup and better specs
  ([#237](https://github.com/albertocavalcante/groovy-lsp/issues/237))
  ([892aacb](https://github.com/albertocavalcante/groovy-lsp/commit/892aacb0b1e693d513bd5be776773126add9ac15))
- **infra:** expose runner ip and update scopes ([#226](https://github.com/albertocavalcante/groovy-lsp/issues/226))
  ([c5ac42e](https://github.com/albertocavalcante/groovy-lsp/commit/c5ac42e70f1c25e0aefe967f4547849fdb39b788))
- **infra:** mark runner ips as sensitive output ([#228](https://github.com/albertocavalcante/groovy-lsp/issues/228))
  ([3865697](https://github.com/albertocavalcante/groovy-lsp/commit/3865697152703c4fc63c5bee9331bfd72aa80fe4))
- **infra:** prune offline runners before destroying
  ([#242](https://github.com/albertocavalcante/groovy-lsp/issues/242))
  ([8d93bd5](https://github.com/albertocavalcante/groovy-lsp/commit/8d93bd508c2bbc03f4a7b0cbd1a75b9f9d190349))
- Integrates Magalu Cloud Self-Hosted Runner ([#214](https://github.com/albertocavalcante/groovy-lsp/issues/214))
  ([a60951e](https://github.com/albertocavalcante/groovy-lsp/commit/a60951ef3219c1f5d0625c498eba49a1db00c294))
- **lsp:** wire GroovyTokenIndex into Spock completion gating
  ([#211](https://github.com/albertocavalcante/groovy-lsp/issues/211))
  ([f110795](https://github.com/albertocavalcante/groovy-lsp/commit/f1107951a80d1ae96cf1394895f7220c28c418da))
- **parser:** add compilePhase option ([#202](https://github.com/albertocavalcante/groovy-lsp/issues/202))
  ([04e4161](https://github.com/albertocavalcante/groovy-lsp/commit/04e4161c11bc24425fd480dbf63f54a88369c13f))
- **parser:** implement deterministic GroovyTokenIndex using lexer classification
  ([#210](https://github.com/albertocavalcante/groovy-lsp/issues/210))
  ([10e2a43](https://github.com/albertocavalcante/groovy-lsp/commit/10e2a438cb1732fe76ef6f6d1e6aab70670a5f38))
- scaffold spock support ([#200](https://github.com/albertocavalcante/groovy-lsp/issues/200))
  ([122967e](https://github.com/albertocavalcante/groovy-lsp/commit/122967e02e34349cf3a7f0f413a5ae1fee48f5dd))
- **spock:** add AST-based spec detection ([#203](https://github.com/albertocavalcante/groovy-lsp/issues/203))
  ([228fa39](https://github.com/albertocavalcante/groovy-lsp/commit/228fa394a1fc46e0e96d95f6a4bc5c9906e290b1))
- **spock:** add SpockBlockIndex for AST-based block detection
  ([#212](https://github.com/albertocavalcante/groovy-lsp/issues/212))
  ([c3c5856](https://github.com/albertocavalcante/groovy-lsp/commit/c3c5856f3b5dfd3126f5db0c93e9b7d31418ba57))

### Bug Fixes

- add CodeNarc Jenkins diagnostics support and fix ruleset resolution
  ([#255](https://github.com/albertocavalcante/groovy-lsp/issues/255))
  ([6b5e488](https://github.com/albertocavalcante/groovy-lsp/commit/6b5e48898546832743baa5ca561d80687e639cfd))
- **build-tool:** resolve detekt issues ([#239](https://github.com/albertocavalcante/groovy-lsp/issues/239))
  ([ed21f9c](https://github.com/albertocavalcante/groovy-lsp/commit/ed21f9ca1a71d112f52dbb6934990df6d309e839))
- **ci:** add checkout step and set magalu as default runner
  ([#235](https://github.com/albertocavalcante/groovy-lsp/issues/235))
  ([6f43f8d](https://github.com/albertocavalcante/groovy-lsp/commit/6f43f8d2c26cadca11bfe4d04bd1caab105ddc17))
- **ci:** add workflow_dispatch to concurrency group
  ([#248](https://github.com/albertocavalcante/groovy-lsp/issues/248))
  ([94aa77b](https://github.com/albertocavalcante/groovy-lsp/commit/94aa77bf4d138388396b1129a10accdc89d90c06))
- **ci:** auto-create TFC workspace on first provision
  ([#222](https://github.com/albertocavalcante/groovy-lsp/issues/222))
  ([b4edf00](https://github.com/albertocavalcante/groovy-lsp/commit/b4edf00dd130ea7f013fb54a1f18bf2d590c2395))
- **e2e:** fix failing tests and remove star imports
  ([#243](https://github.com/albertocavalcante/groovy-lsp/issues/243))
  ([b18cc7f](https://github.com/albertocavalcante/groovy-lsp/commit/b18cc7fff2733ceec2b6363a0cef248b6ac4c411))
- flatten os matrix strategy in ci.yml to fix yaml syntax
  ([#231](https://github.com/albertocavalcante/groovy-lsp/issues/231))
  ([72fe831](https://github.com/albertocavalcante/groovy-lsp/commit/72fe831be67f862de7b0cb4210a23ba1ce5db019))
- **gradle:** improve error logging when dependency resolution fails
  ([#213](https://github.com/albertocavalcante/groovy-lsp/issues/213))
  ([b30e0d5](https://github.com/albertocavalcante/groovy-lsp/commit/b30e0d5d70d90c75eb7b1ed1b5448d5046575f5b))
- **infra:** add missing changes from PR [#214](https://github.com/albertocavalcante/groovy-lsp/issues/214)
  ([#217](https://github.com/albertocavalcante/groovy-lsp/issues/217))
  ([a9220e7](https://github.com/albertocavalcante/groovy-lsp/commit/a9220e74dbb1f3c5de52c345dc61a509da96b5d4))
- **infra:** update module ref to latest commit (76b92b2)
  ([#224](https://github.com/albertocavalcante/groovy-lsp/issues/224))
  ([85640ec](https://github.com/albertocavalcante/groovy-lsp/commit/85640eca58a040a01f5c8c0c38e98b16bc9e6d2e))
- **infra:** upgrade Terraform to 1.11.4 for WriteOnly attribute support
  ([#223](https://github.com/albertocavalcante/groovy-lsp/issues/223))
  ([ba71b1e](https://github.com/albertocavalcante/groovy-lsp/commit/ba71b1ed21f647377a8122f7ef56ea19ffc035fb))
- **infra:** use cloud block instead of remote backend
  ([#220](https://github.com/albertocavalcante/groovy-lsp/issues/220))
  ([c0ad2e0](https://github.com/albertocavalcante/groovy-lsp/commit/c0ad2e02a6ee99f2b167e4bd8089febc2aaa237b))
- **lsp:** compile on-demand for definition ([#204](https://github.com/albertocavalcante/groovy-lsp/issues/204))
  ([c6e3faf](https://github.com/albertocavalcante/groovy-lsp/commit/c6e3faf1d6fdb3bb8f9cdde82739390794bbbd9a))
- resolve thread starvation deadlock in ConcurrencyStressTest
  ([#250](https://github.com/albertocavalcante/groovy-lsp/issues/250))
  ([6bea244](https://github.com/albertocavalcante/groovy-lsp/commit/6bea2443b8d23c4060e9aa9bff0bc653c686cc2c))

### Performance Improvements

- **ci:** eliminate polling waste with event-driven runner provisioning
  ([#245](https://github.com/albertocavalcante/groovy-lsp/issues/245))
  ([18ccf89](https://github.com/albertocavalcante/groovy-lsp/commit/18ccf89fa89a6a1b7a3ed57b2d5824dd83b4079c))
- **gradle:** optimize JVM args for 16GB runner ([#238](https://github.com/albertocavalcante/groovy-lsp/issues/238))
  ([500fe14](https://github.com/albertocavalcante/groovy-lsp/commit/500fe14d32b80890060c8489da72f8eb38220893))

## [0.3.4](https://github.com/albertocavalcante/groovy-lsp/compare/v0.3.3...v0.3.4) (2025-12-17)

### Features

- add exponential backoff retry for Gradle lock timeout
  ([#198](https://github.com/albertocavalcante/groovy-lsp/issues/198))
  ([876fb3e](https://github.com/albertocavalcante/groovy-lsp/commit/876fb3e8a6bf8a827d4dd219b4073bc7157e3352))
- **jenkins:** improve vars completion and definition behavior
  ([#197](https://github.com/albertocavalcante/groovy-lsp/issues/197))
  ([37ffa9e](https://github.com/albertocavalcante/groovy-lsp/commit/37ffa9eaa0e109ecbbf520a48602bc104b3c9ec0))

## [0.3.3](https://github.com/albertocavalcante/groovy-lsp/compare/v0.3.2...v0.3.3) (2025-12-17)

### Bug Fixes

- **deps:** update mavenembedder to v3.9.12 ([#189](https://github.com/albertocavalcante/groovy-lsp/issues/189))
  ([8182094](https://github.com/albertocavalcante/groovy-lsp/commit/81820946d9ec4173ee014987f365bfb78f2830d1))

### Performance Improvements

- **codenarc:** cache ruleset files and speed up tests
  ([#194](https://github.com/albertocavalcante/groovy-lsp/issues/194))
  ([8eb6de9](https://github.com/albertocavalcante/groovy-lsp/commit/8eb6de95c88762f020f5a7d8b7279450a0ef814b))

## [0.3.2](https://github.com/albertocavalcante/groovy-lsp/compare/v0.3.1...v0.3.2) (2025-12-17)

### Features

- implement Flow-based diagnostic provider architecture
  ([#191](https://github.com/albertocavalcante/groovy-lsp/issues/191))
  ([0d5ea82](https://github.com/albertocavalcante/groovy-lsp/commit/0d5ea823b9cdae4e5509a73484e846d7002add15))
- Jenkins semantic tokens for enhanced syntax highlighting
  ([#184](https://github.com/albertocavalcante/groovy-lsp/issues/184))
  ([55a003c](https://github.com/albertocavalcante/groovy-lsp/commit/55a003c45843c384a69433cfaf475a527057761e))
- **jenkins:** enhanced vars/ support with semantic tokens and hover docs
  ([#190](https://github.com/albertocavalcante/groovy-lsp/issues/190))
  ([f335ab6](https://github.com/albertocavalcante/groovy-lsp/commit/f335ab6a3644862cf8a9faae466bd692309547ee))
- **jenkins:** implement layered plugin discovery ([#188](https://github.com/albertocavalcante/groovy-lsp/issues/188))
  ([bf84cc9](https://github.com/albertocavalcante/groovy-lsp/commit/bf84cc954df06985481434a2733a9e839e79c87d))

## [0.3.1](https://github.com/albertocavalcante/groovy-lsp/compare/v0.3.0...v0.3.1) (2025-12-16)

### Bug Fixes

- **deps:** update dependency com.github.javaparser:javaparser-core to v3.27.1
  ([#181](https://github.com/albertocavalcante/groovy-lsp/issues/181))
  ([79f3515](https://github.com/albertocavalcante/groovy-lsp/commit/79f3515526730959fb19e151cb1c0bd2bcef65ff))
- **formatter:** preserve shebangs in Groovy scripts
  ([#183](https://github.com/albertocavalcante/groovy-lsp/issues/183))
  ([1d72f2a](https://github.com/albertocavalcante/groovy-lsp/commit/1d72f2af361fd7ba7cf2154761ddacf391b47a26))

## [0.3.0](https://github.com/albertocavalcante/groovy-lsp/compare/v0.2.0...v0.3.0) (2025-12-16)

### ⚠ BREAKING CHANGES

- **codeaction:** implement textDocument/codeAction for imports, formatting, and lint fixes
  ([#114](https://github.com/albertocavalcante/groovy-lsp/issues/114))

### Features

- add bundled Jenkins metadata scaffold ([#145](https://github.com/albertocavalcante/groovy-lsp/issues/145))
  ([69d1aad](https://github.com/albertocavalcante/groovy-lsp/commit/69d1aad785693eb4139d32c611423756a8f50e23))
- add core infrastructure for CodeNarc lint fixes ([#158](https://github.com/albertocavalcante/groovy-lsp/issues/158))
  ([e0d5083](https://github.com/albertocavalcante/groovy-lsp/commit/e0d5083d631cb5e7fc722efc3c934e3f06c85f13))
- add groovydoc extraction to hover and signature help
  ([#112](https://github.com/albertocavalcante/groovy-lsp/issues/112))
  ([22cfeca](https://github.com/albertocavalcante/groovy-lsp/commit/22cfecafe2207a697d73896d48a7c1d31e4cb835))
- add Jenkins map-key completions and expanded metadata
  ([#148](https://github.com/albertocavalcante/groovy-lsp/issues/148))
  ([791a15d](https://github.com/albertocavalcante/groovy-lsp/commit/791a15d3bf6a489c56d9cd728d385f19089a1c99))
- add support for goto definition in JAR dependencies
  ([#142](https://github.com/albertocavalcante/groovy-lsp/issues/142))
  ([b53887b](https://github.com/albertocavalcante/groovy-lsp/commit/b53887b4b8500c76d35ecb4a9de0f42f2c823e32))
- build tool abstraction and Maven support ([#168](https://github.com/albertocavalcante/groovy-lsp/issues/168))
  ([88b2bb9](https://github.com/albertocavalcante/groovy-lsp/commit/88b2bb92ac05514e5bb85a7add2a05837b2285b2))
- **codeaction:** implement textDocument/codeAction for imports, formatting, and lint fixes
  ([#114](https://github.com/albertocavalcante/groovy-lsp/issues/114))
  ([a4661b6](https://github.com/albertocavalcante/groovy-lsp/commit/a4661b639b2bbd79630ba8a54e12fddd9fd85ef9))
- complete CodeNarc lint fixes Phase 4 - safety validation and integration
  ([#164](https://github.com/albertocavalcante/groovy-lsp/issues/164))
  ([d385a3d](https://github.com/albertocavalcante/groovy-lsp/commit/d385a3d0ae68551ebe6a385c8109fb1b031bcdda))
- complete Phase 2 import cleanup fixes for CodeNarc lint
  ([#162](https://github.com/albertocavalcante/groovy-lsp/issues/162))
  ([43e1574](https://github.com/albertocavalcante/groovy-lsp/commit/43e1574e43c9e9383c3a6bca84fd77395d1a4689))
- default to recursive ast visitor in lsp ([#139](https://github.com/albertocavalcante/groovy-lsp/issues/139))
  ([8d99ead](https://github.com/albertocavalcante/groovy-lsp/commit/8d99eade4bc0cead370efbf511ae9ea0c9f6092f))
- **definition:** integrate SourceNavigationService for lazy source JAR fetching
  ([#176](https://github.com/albertocavalcante/groovy-lsp/issues/176))
  ([495b502](https://github.com/albertocavalcante/groovy-lsp/commit/495b5029b0d75aa1d9c94cf678f095bca14b666a))
- fix race condition and symbol resolution for goto-definition
  ([#141](https://github.com/albertocavalcante/groovy-lsp/issues/141))
  ([a32958f](https://github.com/albertocavalcante/groovy-lsp/commit/a32958f25d16117ffd895d03bbf141273d34e40e))
- implement CodeNarc lint fixes Phase 1 - whitespace handlers
  ([#161](https://github.com/albertocavalcante/groovy-lsp/issues/161))
  ([63b6608](https://github.com/albertocavalcante/groovy-lsp/commit/63b6608d6d901084aa9694b83091ae4b6d189102))
- Implement GDK and Type Parameter completion ([#143](https://github.com/albertocavalcante/groovy-lsp/issues/143))
  ([8664629](https://github.com/albertocavalcante/groovy-lsp/commit/86646296f34f3d97fd22d58fd3d901236f634355))
- implement TrailingWhitespace fix handler ([#159](https://github.com/albertocavalcante/groovy-lsp/issues/159))
  ([461d2a8](https://github.com/albertocavalcante/groovy-lsp/commit/461d2a80b59c5399bf8d32850b21a7e8454f303c))
- implement UnnecessaryPublicModifier lint fix handler
  ([#163](https://github.com/albertocavalcante/groovy-lsp/issues/163))
  ([ce71af1](https://github.com/albertocavalcante/groovy-lsp/commit/ce71af1c7f81660dac8b75b7e2abb0cbbc226bf1))
- improve java source navigation with accurate line numbers and javadoc hover
  ([#177](https://github.com/albertocavalcante/groovy-lsp/issues/177))
  ([2f16a3a](https://github.com/albertocavalcante/groovy-lsp/commit/2f16a3a32842649cc64c13805f484af8dbf4d93e))
- improve type inference with generics support and fix forEach completion
  ([#144](https://github.com/albertocavalcante/groovy-lsp/issues/144))
  ([db6b45e](https://github.com/albertocavalcante/groovy-lsp/commit/db6b45eb653181b13d279406e1877fa58abeed79))
- **jenkins:** add first-class Jenkins pipeline support with @Library resolution and GDSL metadata
  ([#123](https://github.com/albertocavalcante/groovy-lsp/issues/123))
  ([b1160c1](https://github.com/albertocavalcante/groovy-lsp/commit/b1160c1f2e617c485e98dd78bf1e2b522127803a))
- **jenkins:** add version-aware plugin resolution and documentation provider
  ([#175](https://github.com/albertocavalcante/groovy-lsp/issues/175))
  ([a940862](https://github.com/albertocavalcante/groovy-lsp/commit/a940862a2544b8cc6583beedc98930b6a096831a))
- **jenkins:** auto-add src directory to classpath for shared libraries
  ([#170](https://github.com/albertocavalcante/groovy-lsp/issues/170))
  ([39d1529](https://github.com/albertocavalcante/groovy-lsp/commit/39d1529633d9c371679aa3c394617479b78877bb))
- **jenkins:** expand Jenkins step metadata and add hover documentation
  ([#174](https://github.com/albertocavalcante/groovy-lsp/issues/174))
  ([0734f19](https://github.com/albertocavalcante/groovy-lsp/commit/0734f192257e7fb6b29fc033430d5d56e39aa5d0))
- Maven Embedder integration with build tool consolidation
  ([#171](https://github.com/albertocavalcante/groovy-lsp/issues/171))
  ([a0f6dfb](https://github.com/albertocavalcante/groovy-lsp/commit/a0f6dfb5e2320721eb6fa2d91f3da09c245af2fe))
- **parser:** add full groovy operator support to recursive visitor
  ([#133](https://github.com/albertocavalcante/groovy-lsp/issues/133))
  ([4188412](https://github.com/albertocavalcante/groovy-lsp/commit/4188412d394d584e49d97694488bdcbdbd8023a7))
- recursive AST visitor with comprehensive parity testing and documentation
  ([#132](https://github.com/albertocavalcante/groovy-lsp/issues/132))
  ([813a1cf](https://github.com/albertocavalcante/groovy-lsp/commit/813a1cf01d507683615e01213efc10f9d09e876d))
- **rename:** implement workspace-wide rename refactoring
  ([#109](https://github.com/albertocavalcante/groovy-lsp/issues/109))
  ([fa2d8ea](https://github.com/albertocavalcante/groovy-lsp/commit/fa2d8ea0eb8ff8dce25d13b2af38777f9fbe2dd2))
- surface bundled Jenkins step completions ([#147](https://github.com/albertocavalcante/groovy-lsp/issues/147))
  ([b45777f](https://github.com/albertocavalcante/groovy-lsp/commit/b45777f23113d6764dd259e0d14c2df998b61183))
- use JavaParser for Java source inspection with hermetic tests
  ([#180](https://github.com/albertocavalcante/groovy-lsp/issues/180))
  ([739ba29](https://github.com/albertocavalcante/groovy-lsp/commit/739ba29afd887b12fd91bcd5eb806375faf259be))

### Bug Fixes

- bundle groovy-macro to resolve AbstractMethodError
  ([#169](https://github.com/albertocavalcante/groovy-lsp/issues/169))
  ([16aeda5](https://github.com/albertocavalcante/groovy-lsp/commit/16aeda52662dfacc8ec7469557ad3503e52dded3))
- **deps:** update dependency ch.qos.logback:logback-classic to v1.5.22
  ([#154](https://github.com/albertocavalcante/groovy-lsp/issues/154))
  ([27e65ad](https://github.com/albertocavalcante/groovy-lsp/commit/27e65ad062ef25c0adedf3712e63f42a80c1bd09))
- **deps:** update dependency com.fasterxml.jackson:jackson-bom to v2.20.1
  ([#90](https://github.com/albertocavalcante/groovy-lsp/issues/90))
  ([d2b2019](https://github.com/albertocavalcante/groovy-lsp/commit/d2b20190e46d7e4f92c58f39daf12a198261e096))
- **deps:** update dependency io.mockk:mockk to v1.14.7
  ([#151](https://github.com/albertocavalcante/groovy-lsp/issues/151))
  ([010e314](https://github.com/albertocavalcante/groovy-lsp/commit/010e314458fb792be09febb439115de0b51189f3))
- **deps:** update dependency net.jqwik:jqwik to v1.9.3
  ([#94](https://github.com/albertocavalcante/groovy-lsp/issues/94))
  ([ecc8b9f](https://github.com/albertocavalcante/groovy-lsp/commit/ecc8b9feb6235b85a9822a1c1c8593e5dbe662b4))
- **deps:** update dependency org.codenarc:codenarc to v3.7.0-groovy-4.0
  ([#93](https://github.com/albertocavalcante/groovy-lsp/issues/93))
  ([647e0fb](https://github.com/albertocavalcante/groovy-lsp/commit/647e0fb34e4c04766079907dc425616d62c7a186))
- **deps:** update dependency org.jetbrains.kotlinx:kotlinx-serialization-json to v1.9.0
  ([#146](https://github.com/albertocavalcante/groovy-lsp/issues/146))
  ([863958d](https://github.com/albertocavalcante/groovy-lsp/commit/863958d28bf6cc88f66e426fee572b6b44cac455))
- **deps:** update junit-framework monorepo ([#58](https://github.com/albertocavalcante/groovy-lsp/issues/58))
  ([5900a0b](https://github.com/albertocavalcante/groovy-lsp/commit/5900a0b5be33cfa0c218bbcc9c5f493889bdd158))
- **deps:** update junit-framework monorepo to v6 ([#37](https://github.com/albertocavalcante/groovy-lsp/issues/37))
  ([d37ecb7](https://github.com/albertocavalcante/groovy-lsp/commit/d37ecb7a57f55604ed0672209bafa7b832dcab7e))
- **deps:** update mavenresolver to v1.9.25 ([#172](https://github.com/albertocavalcante/groovy-lsp/issues/172))
  ([7a1b343](https://github.com/albertocavalcante/groovy-lsp/commit/7a1b343eeecca966695a364d43c362fea047b9b8))
- ensure resource cleanup in CLI commands to prevent CI hangs
  ([#102](https://github.com/albertocavalcante/groovy-lsp/issues/102))
  ([de2138b](https://github.com/albertocavalcante/groovy-lsp/commit/de2138b265840fa7fe792b7af4b9834e7cfefb0b))
- isolate e2e gradle cache shutdown ([#126](https://github.com/albertocavalcante/groovy-lsp/issues/126))
  ([dca8ed9](https://github.com/albertocavalcante/groovy-lsp/commit/dca8ed929d466faa8a85d43db7e69cc09508045c))
- **release:** add timeout, default to self-hosted, and fix jar paths
  ([#106](https://github.com/albertocavalcante/groovy-lsp/issues/106))
  ([1bfc5e4](https://github.com/albertocavalcante/groovy-lsp/commit/1bfc5e4363c301dd4b7116d819eadc42f265d131))
- repair nightly workflow indentation ([#128](https://github.com/albertocavalcante/groovy-lsp/issues/128))
  ([a57308c](https://github.com/albertocavalcante/groovy-lsp/commit/a57308c9f545e982f01eef51dafb9566a5ef6762))
- resolve configuration cache violation in printVersion task
  ([#98](https://github.com/albertocavalcante/groovy-lsp/issues/98))
  ([e6c955e](https://github.com/albertocavalcante/groovy-lsp/commit/e6c955e7ff5e8cbce25cda7cedebc7e20cc40c58))
- stabilize gradle classpath and navigation ([#167](https://github.com/albertocavalcante/groovy-lsp/issues/167))
  ([7add06d](https://github.com/albertocavalcante/groovy-lsp/commit/7add06db9260e8cda8af6f7c88f8672c63388064))

### Performance Improvements

- optimize CI test execution and improve observability
  ([#101](https://github.com/albertocavalcante/groovy-lsp/issues/101))
  ([4d626d0](https://github.com/albertocavalcante/groovy-lsp/commit/4d626d02828832e77282f64604bc3867d9b038fe))
- **parser:** optimize recursive visitor allocation using inline functions
  ([#135](https://github.com/albertocavalcante/groovy-lsp/issues/135))
  ([4133bf8](https://github.com/albertocavalcante/groovy-lsp/commit/4133bf81bdabe3d64e6dc0fe21c91ef74069e386))

## [0.2.0](https://github.com/albertocavalcante/groovy-lsp/compare/v0.1.0...v0.2.0) (2025-11-23)

### ⚠ BREAKING CHANGES

- Real Groovy compilation with AST-based language features
  ([#3](https://github.com/albertocavalcante/groovy-lsp/issues/3))

### Features

- add build configuration for CodeNarc integration ([#40](https://github.com/albertocavalcante/groovy-lsp/issues/40))
  ([7d954ca](https://github.com/albertocavalcante/groovy-lsp/commit/7d954caf1e2f593e9cd9fe8e97fc638debdf5dc0))
- add core CodeNarc integration infrastructure ([#44](https://github.com/albertocavalcante/groovy-lsp/issues/44))
  ([0d9f1a8](https://github.com/albertocavalcante/groovy-lsp/commit/0d9f1a83f0db30cb3c9d99364da061a285354017))
- add e2e tests / fix workspace compilation and duplicate workspace diagnostics
  ([#60](https://github.com/albertocavalcante/groovy-lsp/issues/60))
  ([94ff474](https://github.com/albertocavalcante/groovy-lsp/commit/94ff4744c01e70350c15c06cd0d61b49bbcb2f8c))
- add gradle-pre-commit-git-hooks with auto-fix capabilities
  ([#30](https://github.com/albertocavalcante/groovy-lsp/issues/30))
  ([a0b40ff](https://github.com/albertocavalcante/groovy-lsp/commit/a0b40ff7fd3fe5b8ee409f51ead01cefb939cb19))
- add initial groovy parser module ([#64](https://github.com/albertocavalcante/groovy-lsp/issues/64))
  ([c6a7d3a](https://github.com/albertocavalcante/groovy-lsp/commit/c6a7d3a029c40c87d6eeea2c41f5af2a7069dcc6))
- add Kotlin LSP installer script for VS Code compatible editors
  ([#97](https://github.com/albertocavalcante/groovy-lsp/issues/97))
  ([d7270ff](https://github.com/albertocavalcante/groovy-lsp/commit/d7270ffd6ccb58fb4f84e6d7af9683d5925c2ba9))
- add lintFix task for auto-correcting code quality issues
  ([#27](https://github.com/albertocavalcante/groovy-lsp/issues/27))
  ([a3f51f8](https://github.com/albertocavalcante/groovy-lsp/commit/a3f51f8e17d7894a144e3ef8734cdf14755a4a01))
- add Makefile with development shortcuts ([#33](https://github.com/albertocavalcante/groovy-lsp/issues/33))
  ([0db7744](https://github.com/albertocavalcante/groovy-lsp/commit/0db77442873d7cbc58ed18c88d4319d4e50c5c4b))
- add OpenRewrite formatter and telemetry instrumentation
  ([#56](https://github.com/albertocavalcante/groovy-lsp/issues/56))
  ([a3a11a4](https://github.com/albertocavalcante/groovy-lsp/commit/a3a11a4eb05319a29ea7d5fd855756cc0c6b72b4))
- add RHEL-based devcontainer ([#85](https://github.com/albertocavalcante/groovy-lsp/issues/85))
  ([7d26276](https://github.com/albertocavalcante/groovy-lsp/commit/7d26276dd92dce864a243031edb68832d981df31))
- add signature help support ([#62](https://github.com/albertocavalcante/groovy-lsp/issues/62))
  ([8af682c](https://github.com/albertocavalcante/groovy-lsp/commit/8af682c1f6ddf604113102e455b99823fa98103b))
- add type definition support for Groovy LSP ([#28](https://github.com/albertocavalcante/groovy-lsp/issues/28))
  ([cefe0c8](https://github.com/albertocavalcante/groovy-lsp/commit/cefe0c8f864e5beda1a6f805fb516b5e3f4c2a42))
- advertise formatting and strengthen lsp coverage ([#59](https://github.com/albertocavalcante/groovy-lsp/issues/59))
  ([a5b0f37](https://github.com/albertocavalcante/groovy-lsp/commit/a5b0f37327376c05857394b41170fdee3da6078a))
- **ci:** enable build scans and improve yaml formatting
  ([#55](https://github.com/albertocavalcante/groovy-lsp/issues/55))
  ([d35b7e1](https://github.com/albertocavalcante/groovy-lsp/commit/d35b7e1ae6910e7c66e00d50381a07d1b34beed8))
- **devcontainer:** enhance devcontainer with Starship, GH CLI, and modern tools
  ([#86](https://github.com/albertocavalcante/groovy-lsp/issues/86))
  ([52521a9](https://github.com/albertocavalcante/groovy-lsp/commit/52521a99cc2ff8d70f30679bfbb3ce81db823d95))
- extract ast/resolution package from original PR [#35](https://github.com/albertocavalcante/groovy-lsp/issues/35)
  ([#48](https://github.com/albertocavalcante/groovy-lsp/issues/48))
  ([926d22b](https://github.com/albertocavalcante/groovy-lsp/commit/926d22b26fbb9afbd1f77fc6f26fcc45260aa750))
- implement centralized coordinate system for LSP/Groovy conversion
  ([#43](https://github.com/albertocavalcante/groovy-lsp/issues/43))
  ([0d2164f](https://github.com/albertocavalcante/groovy-lsp/commit/0d2164f8e483cb1c17a7ee4e3f249b2821700d71))
- implement gopls-inspired CLI commands ([#96](https://github.com/albertocavalcante/groovy-lsp/issues/96))
  ([5fd6689](https://github.com/albertocavalcante/groovy-lsp/commit/5fd66898a4f17d6b258f33652aee6a225569ad64))
- Improve build and test process ([#53](https://github.com/albertocavalcante/groovy-lsp/issues/53))
  ([21b7d86](https://github.com/albertocavalcante/groovy-lsp/commit/21b7d865cc8348eb7f0c86e0eaec836266cdb733))
- initial Groovy LSP implementation
  ([2cb1190](https://github.com/albertocavalcante/groovy-lsp/commit/2cb1190bd2345becf27add226241b34b18eeda34))
- integrate SonarCloud coverage reporting in CI workflow
  ([#29](https://github.com/albertocavalcante/groovy-lsp/issues/29))
  ([7e42933](https://github.com/albertocavalcante/groovy-lsp/commit/7e429330c72675541e2fde6aeb4c82494d8d3a99))
- non-blocking Gradle dependency resolution ([#19](https://github.com/albertocavalcante/groovy-lsp/issues/19))
  ([0107e1d](https://github.com/albertocavalcante/groovy-lsp/commit/0107e1d93e85adb04bd13584acd01132516dfbac))
- provider architecture with comprehensive AST utilities and LSP features
  ([#5](https://github.com/albertocavalcante/groovy-lsp/issues/5))
  ([916c6e1](https://github.com/albertocavalcante/groovy-lsp/commit/916c6e1ef7f994478643d97260dc7b943cc6d1d3))
- Real Groovy compilation with AST-based language features
  ([#3](https://github.com/albertocavalcante/groovy-lsp/issues/3))
  ([5d03312](https://github.com/albertocavalcante/groovy-lsp/commit/5d033129dea9fd2950906ccbb33f89868fcbaff0))
- **tools:** add interactive issue wizard ([#82](https://github.com/albertocavalcante/groovy-lsp/issues/82))
  ([61e08b7](https://github.com/albertocavalcante/groovy-lsp/commit/61e08b73ce87d01cf1befc850ff783515cf23fda))

### Bug Fixes

- **deps:** update dependency ch.qos.logback:logback-classic to v1.5.18
  ([#7](https://github.com/albertocavalcante/groovy-lsp/issues/7))
  ([cd9201a](https://github.com/albertocavalcante/groovy-lsp/commit/cd9201ae427b8ea844b50169cf4fc29ac9487669))
- **deps:** update dependency ch.qos.logback:logback-classic to v1.5.21
  ([#38](https://github.com/albertocavalcante/groovy-lsp/issues/38))
  ([0d7a95b](https://github.com/albertocavalcante/groovy-lsp/commit/0d7a95ba8f436525a48e9ef585738d76dad3dd9b))
- **deps:** update dependency com.jayway.jsonpath:json-path to v2.10.0
  ([#91](https://github.com/albertocavalcante/groovy-lsp/issues/91))
  ([16a6e3c](https://github.com/albertocavalcante/groovy-lsp/commit/16a6e3c287e0774e5a80f7744ae5c1e019c125e4))
- **deps:** update dependency io.mockk:mockk to v1.14.6
  ([#41](https://github.com/albertocavalcante/groovy-lsp/issues/41))
  ([1e8266a](https://github.com/albertocavalcante/groovy-lsp/commit/1e8266afbb90b88b30e31dd582c671bb8ea4f6ab))
- **deps:** update dependency org.assertj:assertj-core to v3.27.6
  ([#42](https://github.com/albertocavalcante/groovy-lsp/issues/42))
  ([23d1025](https://github.com/albertocavalcante/groovy-lsp/commit/23d10255ba72c23f664b984bec9f04b55e7a918c))
- **deps:** update dependency org.codenarc:codenarc to v3.6.0
  ([#45](https://github.com/albertocavalcante/groovy-lsp/issues/45))
  ([0879ecf](https://github.com/albertocavalcante/groovy-lsp/commit/0879ecfbcabc86f1ebc44fb9095b3bfaa0257650))
- **deps:** update dependency org.gradle:gradle-tooling-api to v9.2.1
  ([#76](https://github.com/albertocavalcante/groovy-lsp/issues/76))
  ([cf4d78b](https://github.com/albertocavalcante/groovy-lsp/commit/cf4d78b0e5f39fdfb558dd84293e420e81e75c41))
- **deps:** update dependency org.junit.jupiter:junit-jupiter to v5.13.4
  ([#16](https://github.com/albertocavalcante/groovy-lsp/issues/16))
  ([d06e4af](https://github.com/albertocavalcante/groovy-lsp/commit/d06e4af48b1b405998a71060c9828d8d9f17e73c))
- **deps:** update dependency org.junit.jupiter:junit-jupiter to v5.14.0
  ([#36](https://github.com/albertocavalcante/groovy-lsp/issues/36))
  ([8a1b8ad](https://github.com/albertocavalcante/groovy-lsp/commit/8a1b8addd312ab7a1a9f58ba67c16a1e5a7a0138))
- **deps:** update dependency org.openrewrite:rewrite-groovy to v8.66.1
  ([#57](https://github.com/albertocavalcante/groovy-lsp/issues/57))
  ([e3185e5](https://github.com/albertocavalcante/groovy-lsp/commit/e3185e50effad073cd687e6860925b2bde96f3c9))
- **deps:** update dependency org.openrewrite:rewrite-groovy to v8.67.0
  ([#77](https://github.com/albertocavalcante/groovy-lsp/issues/77))
  ([728a3a4](https://github.com/albertocavalcante/groovy-lsp/commit/728a3a4f2bbd83759db1c5deb23c6d6ade9b21ff))
- **deps:** update dependency org.slf4j:slf4j-api to v2.0.17
  ([#12](https://github.com/albertocavalcante/groovy-lsp/issues/12))
  ([2dff2cf](https://github.com/albertocavalcante/groovy-lsp/commit/2dff2cf14a1eb1364e2f8ebcbd9738c2b53e9a1f))
- **deps:** update groovy monorepo to v4.0.29 ([#52](https://github.com/albertocavalcante/groovy-lsp/issues/52))
  ([afab171](https://github.com/albertocavalcante/groovy-lsp/commit/afab171f0480f01ede014548a534f52ef776fd7e))
- implement CodeNarc diagnostic triplication fix ([#46](https://github.com/albertocavalcante/groovy-lsp/issues/46))
  ([9db68e6](https://github.com/albertocavalcante/groovy-lsp/commit/9db68e611a80f19f75fe41b3743bbc9e10723537))
- resolve critical detekt issues and failing hover test
  ([#14](https://github.com/albertocavalcante/groovy-lsp/issues/14))
  ([998343c](https://github.com/albertocavalcante/groovy-lsp/commit/998343cd08bc22c227ea7dc8301470fce938fa98))
- resolve detekt code quality warnings ([#26](https://github.com/albertocavalcante/groovy-lsp/issues/26))
  ([d91d452](https://github.com/albertocavalcante/groovy-lsp/commit/d91d45281f46796bc6b9a27fee2e5eef373ecb6a))
