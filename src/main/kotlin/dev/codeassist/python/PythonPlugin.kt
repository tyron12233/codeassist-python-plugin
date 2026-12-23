package dev.codeassist.python

import dev.codeassist.python.build.PythonRunTaskProvider
import dev.codeassist.python.build.PythonTestProvider
import dev.codeassist.python.editor.PythonRunGutter
import dev.codeassist.python.editor.formatting.PythonFormatAction
import dev.codeassist.python.language.PythonLanguageServer
import dev.codeassist.python.language.diagnostics.PythonCheckWorker
import dev.codeassist.python.language.diagnostics.PythonMissingRequirementProvider
import dev.codeassist.python.language.diagnostics.PythonPyflakesProvider
import dev.codeassist.python.language.diagnostics.PythonStdlibModules
import dev.codeassist.python.language.imports.PythonImportScan
import dev.codeassist.python.language.imports.PythonNameIndex
import dev.codeassist.python.language.quickfixes.PythonQuickFixProvider
import dev.codeassist.python.project.PythonContextProvider
import dev.codeassist.python.project.PythonFacetCodec
import dev.codeassist.python.project.PythonImporter
import dev.codeassist.python.project.PythonModuleType
import dev.codeassist.python.project.PythonModules
import dev.codeassist.python.project.pip.PYTHON_PACKAGES
import dev.codeassist.python.project.pip.PythonPackageInstaller
import dev.codeassist.python.project.pip.PythonPackageWatcher
import dev.codeassist.python.project.pip.PythonPackages
import dev.codeassist.python.project.pip.PythonPackagesModel
import dev.codeassist.python.project.templates.PythonConsoleTemplate
import dev.codeassist.python.sdk.PythonSdk
import dev.codeassist.python.ui.PythonFileIconProvider
import dev.codeassist.python.ui.PythonPackagesAction
import dev.ide.analysis.DIAGNOSTIC_PROVIDER_EP
import dev.ide.analysis.QUICK_FIX_PROVIDER_EP
import dev.ide.build.RUN_TASK_PROVIDER_EP
import dev.ide.build.TEST_PROVIDER_EP
import dev.ide.lang.COMPILATION_CONTEXT_PROVIDER_EP
import dev.ide.lang.FILE_TYPE_EP
import dev.ide.lang.FileTypeMapping
import dev.ide.lang.LanguageId
import dev.ide.lsp.LANGUAGE_SERVER_EP
import dev.ide.model.FACET_CODEC_EP
import dev.ide.model.FileIconExtensionPoint
import dev.ide.model.ModuleTypeExtensionPoint
import dev.ide.model.sync.PROJECT_IMPORTER_EP
import dev.ide.model.template.ProjectTemplateExtensionPoint
import dev.ide.platform.ServiceScopeLevel
import dev.ide.platform.log.Logger
import dev.ide.platform.notify.USER_MESSAGES
import dev.ide.platform.notify.UserMessages
import dev.ide.plugin.Plugin
import dev.ide.plugin.PluginRegistration
import dev.ide.plugin.action.UI_ACTION_EP
import dev.ide.plugin.editor.EDITOR_DECORATION_EP
import java.nio.file.Paths

class PythonPlugin : Plugin {

    // Resources owned beyond registry contributions. dispose() stops them so they cannot outlive the plugin.
    private var pyflakes: PythonPyflakesProvider? = null
    private var installer: PythonPackageInstaller? = null
    private var watcher: PythonPackageWatcher? = null
    private var packagesModel: PythonPackagesModel? = null

    override fun register(reg: PluginRegistration) {
        val log = reg.logger("PythonPlugin")
        log.info("loaded")

        val sdk = PythonSdk(reg, reg.logger("PythonSdk"))
        val messages = reg.appServices.getServiceOrNull(USER_MESSAGES)

        registerProjectSupport(reg, sdk)
        registerPackageFeatures(reg, sdk, messages)
        registerDiagnostics(reg, sdk, messages)
        registerActions(reg, sdk, log, messages)
        registerEditorFeatures(reg, sdk)
    }

    private fun registerProjectSupport(
        reg: PluginRegistration,
        sdk: PythonSdk,
    ) {
        reg.register(
            FILE_TYPE_EP,
            FileTypeMapping(listOf(".py"), LanguageId("python")),
        )
        reg.register(ModuleTypeExtensionPoint, PythonModuleType)
        reg.register(ProjectTemplateExtensionPoint, PythonConsoleTemplate())
        reg.register(FileIconExtensionPoint, PythonFileIconProvider)

        // module.toml remains the project model. pyproject.toml is read into its [python] facet,
        // just as Gradle or Amper configuration is read into [android].
        reg.register(FACET_CODEC_EP, PythonFacetCodec)
        reg.register(PROJECT_IMPORTER_EP, PythonImporter(sdk))
    }

    private fun registerPackageFeatures(
        reg: PluginRegistration,
        sdk: PythonSdk,
        messages: UserMessages?,
    ) {
        val packageInstaller = PythonPackageInstaller(
            sdk,
            reg.logger("PythonPip"),
            messages,
        )
        installer = packageInstaller

        watcher = PythonPackageWatcher(reg.messageBus, packageInstaller)

        val packages = PythonPackagesModel(sdk, packageInstaller)
        packagesModel = packages
        reg.service(PYTHON_PACKAGES, ServiceScopeLevel.APPLICATION) { packages }

        reg.register(
            RUN_TASK_PROVIDER_EP,
            PythonRunTaskProvider(sdk, packageInstaller),
        )

        val languageServer = PythonLanguageServer(
            sdk,
            reg.logger("PythonServer"),
            packageInstaller,
        )

        // Push completed installs to running language servers without requiring an app restart.
        packageInstaller.setOnPackagesChanged(languageServer::onPackagesChanged)
        reg.register(LANGUAGE_SERVER_EP, languageServer)

        // The language server can start before PythonModules knows about a module.
        // Retry installation or notify the server when the module becomes available.
        PythonModules.setOnNewModule { module ->
            val dir = Paths.get(module.dir.path)

            if (PythonPackages.hasManifest(dir) && !PythonPackages.isInstalled(sdk.home, dir)) {
                packageInstaller.installInBackground(dir)
            } else {
                languageServer.onPackagesChanged()
            }
        }
    }

    private fun registerDiagnostics(
        reg: PluginRegistration,
        sdk: PythonSdk,
        messages: UserMessages?,
    ) {
        // Both providers share one interpreter process for imports and pyflakes checks.
        val checkWorker = PythonCheckWorker(
            sdk,
            reg.logger("PythonPyflakes"),
        )
        val provider = PythonPyflakesProvider(
            sdk,
            reg.logger("PythonPyflakes"),
            installer!!,
            checkWorker,
        )
        pyflakes = provider
        reg.register(DIAGNOSTIC_PROVIDER_EP, provider)

        val stdlib = PythonStdlibModules(sdk)
        reg.register(
            DIAGNOSTIC_PROVIDER_EP,
            PythonMissingRequirementProvider(
                sdk,
                stdlib,
                PythonImportScan(checkWorker),
                messages,
            ),
        )
        reg.register(
            QUICK_FIX_PROVIDER_EP,
            PythonQuickFixProvider(
                PythonNameIndex(sdk, reg.logger("PythonNameIndex")),
                sdk,
                stdlib,
                messages,
            ),
        )
    }

    private fun registerActions(
        reg: PluginRegistration,
        sdk: PythonSdk,
        log: Logger,
        messages: UserMessages?,
    ) {
        reg.register(UI_ACTION_EP, PythonFormatAction(sdk, log, messages))
        reg.register(UI_ACTION_EP, PythonPackagesAction())
    }

    private fun registerEditorFeatures(reg: PluginRegistration, sdk: PythonSdk) {
        // contextFor() supplies the live Workspace used by PythonContextProvider.
        // The Run gutter uses the module registry and configured run entry point.
        reg.register(COMPILATION_CONTEXT_PROVIDER_EP, PythonContextProvider())
        reg.register(EDITOR_DECORATION_EP, PythonRunGutter())
        reg.register(TEST_PROVIDER_EP, PythonTestProvider(sdk))
    }

    override fun dispose() {
        pyflakes?.dispose()
        pyflakes = null

        watcher?.close()
        watcher = null

        PythonModules.setOnNewModule(null)

        packagesModel?.close()
        packagesModel = null

        installer?.close()
        installer = null
    }
}
