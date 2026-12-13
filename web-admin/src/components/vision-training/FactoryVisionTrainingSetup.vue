<template>
  <el-card class="vision-setup" shadow="never" data-testid="vision-training-setup">
    <el-skeleton v-if="loading" :rows="4" animated />
    <template v-else-if="loadError">
      <el-alert type="error" :closable="false" :title="friendlyError(loadError)" show-icon />
      <el-button class="retry" @click="loadFactory">{{ t('quality.vision.reload') }}</el-button>
      <details class="technical-error"><summary>{{ t('quality.vision.showOriginalReasonToSupport') }}</summary><p>{{ loadError }}</p></details>
    </template>
    <template v-else>
      <div v-if="drafts.length" class="vision-resume">
        <div class="resume-picker"><label for="vision-saved-project">{{ t('quality.vision.viewExistingChecks') }}</label>
          <el-select v-model="selectedProject" id="vision-saved-project" data-testid="vision-saved-project"
            :placeholder="t('quality.vision.chooseACheckToView')" :disabled="busy || projectLoading || !!submitting" @change="loadProject">
            <el-option v-for="(item, index) in drafts" :key="item.project_id" :value="item.project_id" :label="isPreparedExecution(item) ? t('quality.vision.execution', { place: businessValue(item.spec.workstation_id, t('quality.vision.inspectionLocation')) }) : projectLabel(item, index)" />
          </el-select>
        </div>
        <el-button :disabled="busy || projectLoading || !!submitting" @click="newProject">{{ t('quality.vision.newCheck') }}</el-button>
      </div>
      <el-skeleton v-if="projectLoading" :rows="3" animated />
      <template v-else-if="!selectedProject">
        <ol class="wizard-steps" :aria-label="t('quality.vision.newCheckSteps')">
          <li v-for="(label, index) in wizardLabels" :key="label" :class="{ current: wizardStep === index, done: wizardStep > index }"
            :aria-current="wizardStep === index ? 'step' : undefined"><span>{{ index + 1 }}</span>{{ label }}</li>
        </ol>
        <section v-if="wizardStep === 0" data-testid="vision-step-purpose" class="wizard-panel">
          <h2>{{ t('quality.vision.whatDoYouWantToCheck') }}</h2><p class="help">{{ t('quality.vision.chooseOneToPreparePhotosAnd') }}</p>
          <div class="task-choices" data-testid="vision-template">
            <button v-for="item in templates" :key="item.template_id" type="button" :disabled="busy"
              :data-template="item.template_id" :aria-pressed="templateId === item.template_id"
              :class="{ selected: templateId === item.template_id }" @click="chooseTemplate(item.template_id)">
              <strong>{{ templateName(item) }}</strong><span>{{ templateHint(item) }}</span>
            </button>
          </div>
          <el-empty v-if="!templates.length" :description="t('quality.vision.noCheckTypesAvailableForThis')" />
        </section>
        <section v-else-if="wizardStep === 1" data-testid="vision-step-location" class="wizard-panel">
          <h2>{{ t('quality.vision.whereAndWhichProductsWillYou') }}</h2><p class="help">{{ t('quality.vision.useTheNamesNormallyUsedIn') }}</p>
          <el-form label-position="top" :disabled="busy" class="vision-form">
            <el-form-item :label="t('quality.vision.productionLineOrInspectionLocation')" required>
              <el-input v-model="spec.workstation_id" maxlength="100" :placeholder="t('quality.vision.eGPackagingLine1Exit')" data-testid="vision-workstation" />
            </el-form-item>
            <el-form-item :label="t('quality.vision.productsToInspect')" required>
              <el-input v-model="productsText" :list="productListId" :placeholder="t('quality.vision.eGBraisedPorkTrottersDuck')" data-testid="vision-products" />
              <datalist v-if="productOptions.length" :id="productListId"><option v-for="item in productOptions" :key="item" :value="item" /></datalist>
            </el-form-item>
            <el-form-item :label="t('quality.vision.packagingType')" required>
              <el-input v-model="packagingText" :placeholder="t('quality.vision.eG500GBagsFull')" data-testid="vision-packaging" />
            </el-form-item>
          </el-form>
          <p class="help">{{ t('quality.vision.separateProductsOrPackagesWithCommas') }}</p>
          <p v-if="(productsText.trim() && !validScope(spec.product_scope)) || (packagingText.trim() && !validScope(spec.packaging_scope))" class="field-warning">{{ t('quality.vision.checkNamesEnterUpTo100') }}</p>
        </section>
        <section v-else class="wizard-panel" data-testid="vision-preview">
          <h2>{{ t('quality.vision.confirmThisCheck') }}</h2>
          <dl class="business-summary">
            <div><dt>{{ t('quality.vision.checkType') }}</dt><dd>{{ templateName(selectedTemplate) }}</dd></div>
            <div><dt>{{ t('quality.vision.inspectionLocation') }}</dt><dd>{{ spec.workstation_id }}</dd></div>
            <div><dt>{{ t('quality.firstArticle.product') }}</dt><dd>{{ spec.product_scope.join('、') }}</dd></div>
            <div><dt>{{ t('quality.vision.packagingTypeAndFormat') }}</dt><dd>{{ spec.packaging_scope.join('、') }}</dd></div>
          </dl>
          <div class="preparation-note"><strong>{{ t('quality.vision.whatToPrepareNext') }}</strong>
            <ul><li>{{ t('quality.vision.photosOfPassingAndFailingExamples') }}</li><li>{{ t('quality.vision.askTheQualityManagerToDefine') }}</li>
              <li>{{ t('quality.vision.reserveNewFactoryPhotosForA') }}</li></ul>
          </div>
          <p class="help">{{ t('quality.vision.continuePreparingMaterialsAfterSavingSaving') }}</p>
        </section>
        <div class="wizard-actions">
          <el-button v-if="wizardStep > 0" :disabled="busy" @click="wizardStep--">{{ t('quality.vision.back') }}</el-button>
          <el-button type="primary" :loading="busy" :disabled="!canContinue" @click="continueSetup">
            {{ wizardStep === 2 ? (preview ? t('quality.vision.saveCheck') : t('quality.vision.reconfirmCheck')) : t('quality.vision.next') }}
          </el-button>
        </div>
      </template>
      <el-alert v-if="actionError" class="action-error" type="error" :closable="false" :title="friendlyError(actionError)" show-icon />
      <details v-if="actionError" class="technical-error"><summary>{{ t('quality.vision.showOriginalReasonToSupport') }}</summary><p>{{ actionError }}</p></details>
      <div v-if="selectedProject && !draft && !projectLoading" class="recovery-actions">
        <el-button type="primary" @click="loadProject">{{ t('quality.vision.reloadCheck') }}</el-button><el-button @click="newProject">{{ t('quality.vision.backToNewCheck') }}</el-button>
      </div>
      <section v-if="draft && !projectLoading" class="vision-progress" data-testid="vision-project">
        <div class="section-heading"><div><p class="eyebrow">{{ t('quality.vision.factoryCheck') }}</p><h2>{{ templateName(draft.template) }}</h2></div>
          <el-button :loading="projectLoading" :disabled="busy || !!submitting" @click="loadProject">{{ t('quality.vision.updateProgress') }}</el-button></div>
        <dl class="business-summary">
          <div><dt>{{ t('quality.vision.inspectionLocation') }}</dt><dd>{{ businessValue(draft.spec.workstation_id, t('quality.vision.inspectionLocation')) }}</dd></div>
          <div><dt>{{ t('quality.firstArticle.product') }}</dt><dd>{{ businessScope(draft.spec.product_scope, t('quality.firstArticle.product')) }}</dd></div>
          <div><dt>{{ t('quality.vision.packagingTypeAndFormat') }}</dt><dd>{{ businessScope(draft.spec.packaging_scope, t('quality.vision.packagingTypeAndFormat')) }}</dd></div>
        </dl>
        <p v-if="draft.template.scope === 'specialized'" class="help">{{ t('quality.vision.thisCheckIsFactorySpecificOther') }}</p>
        <p v-if="isPreparedExecution(draft)" class="help">{{ t('quality.vision.thisTrainingRecordStartsWithDataset') }}</p>
        <VisionPhotoPreparation v-else :factory-id="factoryId" :project-id="draft.project_id" @execution-linked="linkPreparationExecution" />
        <div v-if="preparedExecutionId" class="preparation-note" data-testid="vision-linked-execution">
          <p>{{ t('quality.vision.photosAndCriteriaAreLinkedTo') }}</p>
          <el-button :disabled="projectLoading || !!submitting" @click="openPreparationExecution">{{ t('quality.vision.viewTrainingProgress') }}</el-button>
        </div>
        <details v-else class="execution-details" :open="isPreparedExecution(draft)"><summary>{{ t('quality.vision.viewBackgroundProgressAndExecutionRecords') }}</summary>
        <div v-if="plan && !isPreparedExecution(draft)" class="next-action" data-testid="vision-next-action">
          <div><strong>{{ nextActionTitle }}</strong><p>{{ nextActionDescription }}</p></div>
          <el-button v-if="nextStage && executable.includes(nextStage)" type="primary" data-testid="vision-next-stage"
            :disabled="!canEnqueue(nextStage)" :loading="!!submitting" @click="enqueue(nextStage)">{{ actionLabels[nextStage] }}</el-button>
          <el-button v-if="nextStage && !canEnqueue(nextStage)" @click="showPreparation = !showPreparation">{{ showPreparation ? t('quality.vision.hideChecklist') : t('quality.vision.viewChecklist') }}</el-button>
        </div>
        <div v-if="showPreparation" class="preparation-note" data-testid="vision-preparation">
          <strong>{{ t('quality.vision.prepareInOrder') }}</strong><ul><li>{{ t('quality.vision.theQualityManagerOrganizesPassingAnd') }}</li>
            <li>{{ t('quality.vision.askSupportToLinkPhotosRequirements') }}</li>
            <li>{{ t('quality.vision.afterTrainingAndEvaluationTestWith') }}</li></ul>
          <el-button text @click="showTechnical = true">{{ t('quality.vision.viewSystemRecordsForSupport') }}</el-button>
        </div>
        <ol v-if="plan" class="progress-list" :aria-label="t('quality.vision.factoryCheckProgress')">
          <li v-for="(item, index) in plan.items.filter(item => !isPreparedExecution(draft) || item.stage !== 'collect')" :key="item.stage" :data-stage="item.stage">
            <span class="stage-number">{{ index + 1 }}</span><span class="stage-name">{{ stageLabels[item.stage] }}</span>
            <el-tag :type="stageStatus(item.stage, item.status) === t('quality.vision.completed') ? 'success' : 'info'">{{ stageStatus(item.stage, item.status) }}</el-tag>
          </li>
        </ol>
        <el-alert v-if="plan" :type="plan.accepted ? 'success' : 'info'" :closable="false" show-icon
          :title="plan.accepted ? t('quality.vision.trialWithNewFactoryPhotosPassed') : t('quality.vision.trialWithNewFactoryPhotosPending')"
          :description="plan.enabled ? t('quality.vision.serverConfirmsTheFactoryModelIs') : t('quality.vision.modelInactiveAFactoryTrialMust')" />
        <section v-if="plan?.blockers.length || jobs.length" class="daily-records">
          <h3>{{ t('quality.vision.progressNotes') }}</h3><p v-for="reason in translatedBlockers" :key="reason">{{ reason }}</p>
          <p v-for="job in jobs" :key="job.job_id">{{ stageLabels[job.stage] }}：{{ jobLabels[job.status] }}<template v-if="job.blocked_reason">。{{ friendlyReason(job.blocked_reason) }}</template></p>
        </section>
        </details>
      </section>
      <div v-if="selectedTemplate && !projectLoading" class="technical-section">
        <el-button text :aria-expanded="showTechnical" data-testid="vision-technical-toggle" @click="showTechnical = !showTechnical">{{ showTechnical ? t('quality.vision.hideSystemRecords') : t('quality.vision.systemRecordsSupport') }}</el-button>
        <section v-if="showTechnical" data-testid="vision-technical-details" class="technical-details">
          <p>{{ t('quality.vision.originalIDsAndSettingsAreRetained') }}</p>
          <p>{{ t('quality.vision.factoryID', { v0: factoryId }) }}<template v-if="draft"> {{ t('quality.vision.projectID', { v0: draft.project_id }) }}</template></p>
          <p>{{ t('quality.vision.originalCheckTypeID', { v0: selectedTemplate.template_id, v1: spec.task_family }) }}<template v-if="selectedTemplate.adapter_id"> · {{ selectedTemplate.adapter_id }}</template></p>
          <p>{{ t('quality.vision.originalLocationProductsPackaging', { v0: spec.workstation_id, v1: spec.product_scope.join('、'), v2: spec.packaging_scope.join('、') }) }}</p>
          <el-form label-position="top" class="vision-form" :disabled="!!draft || busy || !!selectedProject">
            <el-form-item :label="t('quality.vision.factoryExecutionSettings')">
              <el-select v-model="spec.recipe_id" clearable :placeholder="t('quality.vision.noExecutionSettingsLinked')" data-testid="vision-recipe" @change="chooseRecipe">
                <el-option v-for="(item, index) in matchingRecipes" :key="item.recipe_id" :value="item.recipe_id" :disabled="!item.available" :label="t('quality.vision.setting', { n: index + 1, status: item.available ? t('quality.vision.available') : t('quality.vision.awaitingConnection') })" />
              </el-select>
            </el-form-item>
            <el-form-item v-for="field in versionFields" :key="field.key" :label="field.label">
              <el-input v-model="spec[field.key]" maxlength="100" :data-testid="`vision-${field.key}`" :disabled="!!draft || !!spec.recipe_id" />
            </el-form-item>
            <el-form-item v-if="selectedTemplate.ocr_rules_required" :label="t('quality.vision.textValidationRuleRecord')">
              <el-input v-model="spec.ocr_rules_version" maxlength="100" data-testid="vision-ocr_rules_version" :disabled="!!draft || !!spec.recipe_id" />
            </el-form-item>
          </el-form>
          <p>{{ t('quality.vision.recipe', { id: spec.recipe_id || t('quality.vision.notLinked') }) }}</p><p v-for="item in matchingRecipes" :key="item.recipe_id">{{ item.recipe_id }}：{{ item.reason }}</p>
          <p v-for="reason in plan?.blockers" :key="reason">{{ reason }}</p>
          <p v-for="job in jobs" :key="job.job_id">{{ job.job_id }} · {{ job.stage }} · {{ job.status }} {{ job.blocked_reason || '' }}</p>
          <p v-if="draft">{{ t('quality.vision.localizationPreservesOriginalLocationsIDsAnd') }}</p>
        </section>
      </div>
    </template>
  </el-card>
</template>

<script setup lang="ts">
import { useT } from '@/i18n-pilot/useT';
const { t } = useT();
import { computed, ref, watch } from 'vue';
import { ElMessage } from 'element-plus';
import { getVisionTemplates, listVisionDrafts, getVisionDraft, getVisionPlan, listVisionJobs,
  previewVisionTraining, saveVisionDraft, enqueueVisionStage,
  type VisionTaskSpec, type VisionTemplate, type VisionRecipe, type VisionPreview,
  type VisionDraft, type VisionPlan, type VisionJob, type VisionStage, type VisionReceiptStatus } from '@/api/visionTraining';
import { actionLabels, stageLabels, templateName, templateHint, businessValue, businessScope, projectLabel,
  friendlyReason, friendlyError, newSettingReferences } from './presentation';
import VisionPhotoPreparation from './VisionPhotoPreparation.vue';

const props = withDefaults(defineProps<{ factoryId: string; productOptions?: string[] }>(), { productOptions: () => [] });
const jobLabels: Record<VisionJob['status'], string> = {
  get queued() { return t('quality.vision.queued'); },
  get running() { return t('quality.vision.processing'); },
  get succeeded() { return t('quality.vision.completed'); },
  get failed() { return t('quality.vision.processingFailedCheckRecords'); },
  get blocked() { return t('quality.vision.materialsNotReady'); },
};
const executable: VisionStage[] = ['collect', 'dataset', 'train', 'evaluate'];
const wizardLabels = computed(() => [t('quality.vision.chooseACheck'), t('quality.vision.enterProductionDetails'), t('quality.vision.confirmAndSave')]);
const versionFields = [
  { key: 'data_version', get label() { return t('quality.vision.photoRecords'); } },
  { key: 'recipe_version', get label() { return t('quality.vision.executionSettingsRecord'); } },
  { key: 'human_standard_version', get label() { return t('quality.vision.acceptanceCriteriaRecord'); } },
  { key: 'independent_acceptance_version', get label() { return t('quality.vision.factoryTrialPhotoRecord'); } },
] as const;
const emptySpec = (): VisionTaskSpec => ({ factory_id: props.factoryId, workstation_id: '', task_family: '', product_scope: [], packaging_scope: [],
  ...newSettingReferences(), recipe_id: null });
const spec = ref<VisionTaskSpec>(emptySpec()), templateId = ref('');
const templates = ref<VisionTemplate[]>([]), recipes = ref<VisionRecipe[]>([]), drafts = ref<VisionDraft[]>([]), jobs = ref<VisionJob[]>([]);
const preview = ref<VisionPreview | null>(null), draft = ref<VisionDraft | null>(null), plan = ref<VisionPlan | null>(null);
const selectedProject = ref(''), loading = ref(false), busy = ref(false), projectLoading = ref(false), submitting = ref<VisionStage | null>(null);
const preparedExecutionId = ref('');
const loadError = ref(''), actionError = ref('');
const wizardStep = ref(0), showTechnical = ref(false), showPreparation = ref(false);
let factoryGeneration = 0, projectGeneration = 0;
const productListId = computed(() => `vision-products-${props.factoryId}`);
// Frozen preparation executions use a reserved content-derived data version.
function isPreparedExecution(value: VisionDraft): boolean {
  return !!value.spec.recipe_id && /^prep-[0-9a-f]{64}$/.test(value.spec.data_version);
}
const splitScope = (value: string) => value.split(/[、，,\n]/).map(item => item.trim()).filter(Boolean);
const productsInput = ref(''), packagingInput = ref('');
const productsText = computed({ get: () => productsInput.value, set: (value: string) => { productsInput.value = value; spec.value.product_scope = splitScope(value); } });
const packagingText = computed({ get: () => packagingInput.value, set: (value: string) => { packagingInput.value = value; spec.value.packaging_scope = splitScope(value); } });
const selectedTemplate = computed(() => templates.value.find(item => item.template_id === templateId.value));
const matchingRecipes = computed(() => recipes.value.filter(item => item.factory_id === props.factoryId && item.task_family === selectedTemplate.value?.task_family));
const availableRecipe = computed(() => matchingRecipes.value.find(item => item.available && item.recipe_id === spec.value.recipe_id
  && item.recipe_version === spec.value.recipe_version && item.data_version === spec.value.data_version
  && item.human_standard_version === spec.value.human_standard_version
  && item.independent_acceptance_version === spec.value.independent_acceptance_version
  && (item.ocr_rules_version || null) === (spec.value.ocr_rules_version || null)));
const validScope = (values: string[]) => values.length > 0 && values.length <= 100
  && values.every(value => value.trim().length > 0 && value.length <= 100) && new Set(values).size === values.length;
const complete = computed(() => !!selectedTemplate.value && !!spec.value.workstation_id.trim() && spec.value.workstation_id.length <= 100
  && validScope(spec.value.product_scope) && validScope(spec.value.packaging_scope)
  && versionFields.every(field => !!spec.value[field.key].trim() && spec.value[field.key].length <= 100)
  && (!selectedTemplate.value.ocr_rules_required || !!spec.value.ocr_rules_version?.trim()));
const canContinue = computed(() => !busy.value && (wizardStep.value === 0 ? !!selectedTemplate.value : complete.value));
const nextStage = computed(() => plan.value?.items.find(item => item.stage !== 'preview' && item.status !== 'succeeded')?.stage);
const translatedBlockers = computed(() => [...new Set((plan.value?.blockers || []).map(friendlyReason))]);
const nextActionTitle = computed(() => nextStage.value ? t('quality.vision.nextStep', { v0: stageLabels[nextStage.value] }) : t('quality.vision.checkPreparationProgress'));
const nextActionDescription = computed(() => {
  const stage = nextStage.value;
  if (!stage) return plan.value?.enabled ? t('quality.vision.theServerRecordedModelActivationFor') : t('quality.vision.checkTheFactoryTrialAndActivation');
  const job = jobs.value.find(item => item.stage === stage);
  if (job) return job.status === 'queued' || job.status === 'running' ? t('quality.vision.thisStepIsQueuedOrRunning') : t('quality.vision.executionRecordedCheckProgressNotesAnd');
  if (stage === 'independent_acceptance') return t('quality.vision.useFreshFactoryPhotosExcludedFrom');
  if (stage === 'enable') return t('quality.vision.confirmActivationSeparatelyThroughTheRelease');
  if (!availableRecipe.value || !availableRecipe.value.stage_input_hashes?.[stage]) return t('quality.vision.factoryMaterialsOrSettingsAreMissing');
  return canEnqueue(stage) ? t('quality.vision.factorySettingsAreReadySubmitThis') : t('quality.vision.finishThePreviousStepsInOrder');
});
function chooseTemplate(id: string) {
  if (busy.value) return;
  templateId.value = id; spec.value.task_family = selectedTemplate.value?.task_family || '';
  spec.value.recipe_id = null; Object.assign(spec.value, newSettingReferences());
  if (selectedTemplate.value?.ocr_rules_required) spec.value.ocr_rules_version = spec.value.recipe_version;
  // Catalog membership alone cannot prove the recipe fits this product or
  // inspection position. New tasks stay unbound until explicitly configured.
}
watch(() => JSON.stringify(spec.value), () => { preview.value = null; });
function message(error: unknown) { return error instanceof Error ? error.message : t('quality.vision.inspectionServiceUnavailableTryLater'); }
function chooseRecipe() {
  const recipe = matchingRecipes.value.find(item => item.recipe_id === spec.value.recipe_id);
  if (!recipe) { Object.assign(spec.value, newSettingReferences()); if (selectedTemplate.value?.ocr_rules_required) spec.value.ocr_rules_version = spec.value.recipe_version; return; }
  spec.value.recipe_version = recipe.recipe_version;
  spec.value.data_version = recipe.data_version || '';
  spec.value.human_standard_version = recipe.human_standard_version || '';
  spec.value.independent_acceptance_version = recipe.independent_acceptance_version || '';
  spec.value.ocr_rules_version = recipe.ocr_rules_version || null;
}
function newProject() {
  projectGeneration++; selectedProject.value = ''; preparedExecutionId.value = ''; draft.value = null; preview.value = null; plan.value = null; jobs.value = []; actionError.value = '';
  spec.value = emptySpec(); templateId.value = ''; wizardStep.value = 0; showTechnical.value = false; showPreparation.value = false;
  productsInput.value = ''; packagingInput.value = '';
}
async function loadFactory() {
  const generation = ++factoryGeneration, factory = props.factoryId;
  newProject(); templates.value = []; recipes.value = []; drafts.value = [];
  loadError.value = ''; loading.value = true; busy.value = false; projectLoading.value = false; submitting.value = null;
  try {
    const [catalog, saved] = await Promise.all([getVisionTemplates(factory), listVisionDrafts(factory)]);
    if (generation !== factoryGeneration) return;
    if (saved.some(item => item.spec.factory_id !== factory) || catalog.recipes.some(item => item.factory_id !== factory)) throw new Error(t('quality.vision.visionProjectBelongsToADifferent'));
    templates.value = catalog.templates; recipes.value = catalog.recipes; drafts.value = saved;
  } catch (error) { if (generation === factoryGeneration) loadError.value = message(error); }
  finally { if (generation === factoryGeneration) loading.value = false; }
}
async function loadProject() {
  const factory = props.factoryId, project = selectedProject.value, generation = ++projectGeneration, owner = factoryGeneration;
  if (!project) return;
  projectLoading.value = true; actionError.value = ''; preparedExecutionId.value = ''; draft.value = null; preview.value = null; plan.value = null; jobs.value = [];
  spec.value = emptySpec(); templateId.value = ''; showTechnical.value = false; showPreparation.value = false;
  productsInput.value = ''; packagingInput.value = '';
  try {
    const [saved, progress, executions] = await Promise.all([getVisionDraft(factory, project), getVisionPlan(factory, project), listVisionJobs(factory, project)]);
    if (owner !== factoryGeneration || generation !== projectGeneration) return;
    if (saved.spec.factory_id !== factory || saved.project_id !== project || progress.project_id !== project
      || executions.some(job => job.identity.factory_id !== factory || job.identity.project_id !== project)) throw new Error(t('quality.vision.trainingRecordsDoNotMatchThis'));
    templateId.value = saved.template.template_id; spec.value = { ...saved.spec, product_scope: [...saved.spec.product_scope], packaging_scope: [...saved.spec.packaging_scope] };
    productsInput.value = saved.spec.product_scope.join('、'); packagingInput.value = saved.spec.packaging_scope.join('、');
    draft.value = saved; plan.value = progress; jobs.value = executions;
    if (!drafts.value.some(item => item.project_id === saved.project_id)) drafts.value = [saved, ...drafts.value];
  } catch (error) { if (owner === factoryGeneration && generation === projectGeneration) actionError.value = message(error); }
  finally { if (owner === factoryGeneration && generation === projectGeneration) projectLoading.value = false; }
}
function linkPreparationExecution(link: { factoryId: string; projectId: string; executionProjectId: string | null }) {
  if (!draft.value || isPreparedExecution(draft.value) || link.factoryId !== props.factoryId || link.projectId !== draft.value.project_id) return;
  preparedExecutionId.value = link.executionProjectId && link.executionProjectId !== draft.value.project_id ? link.executionProjectId : '';
}
async function openPreparationExecution() {
  if (!preparedExecutionId.value || projectLoading.value || submitting.value) return;
  selectedProject.value = preparedExecutionId.value;
  await loadProject();
}
async function continueSetup() {
  if (!canContinue.value || selectedProject.value) return;
  if (wizardStep.value === 0) { wizardStep.value = 1; return; }
  if (wizardStep.value === 2 && preview.value) { await saveTask(); return; }
  await previewTask(); if (preview.value) wizardStep.value = 2;
}
async function previewTask() {
  if (!complete.value || busy.value || selectedProject.value) return;
  const generation = factoryGeneration, payload: VisionTaskSpec = { ...spec.value, product_scope: [...spec.value.product_scope], packaging_scope: [...spec.value.packaging_scope] }, currentTemplate = templateId.value;
  const fingerprint = JSON.stringify(spec.value);
  busy.value = true; actionError.value = '';
  try {
    const result = await previewVisionTraining(props.factoryId, payload, currentTemplate);
    if (generation !== factoryGeneration || fingerprint !== JSON.stringify(spec.value)) return;
    if (result.spec.factory_id !== props.factoryId) throw new Error(t('quality.vision.previewFactoryMismatch'));
    preview.value = result;
  } catch (error) { if (generation === factoryGeneration) actionError.value = message(error); }
  finally { if (generation === factoryGeneration) busy.value = false; }
}
async function saveTask() {
  const reviewed = preview.value, factory = props.factoryId, generation = factoryGeneration;
  if (!reviewed || busy.value || reviewed.spec.factory_id !== factory) return;
  busy.value = true; actionError.value = '';
  try {
    const saved = await saveVisionDraft(factory, reviewed);
    if (generation !== factoryGeneration) return;
    if (saved.spec.factory_id !== factory) throw new Error(t('quality.vision.savedResultBelongsToAnotherFactory'));
    drafts.value = [saved, ...drafts.value.filter(item => item.project_id !== saved.project_id)];
    selectedProject.value = saved.project_id; await loadProject();
    if (generation === factoryGeneration && !actionError.value) ElMessage.success(t('quality.vision.factoryCheckSaved'));
  } catch (error) { if (generation === factoryGeneration) actionError.value = message(error); }
  finally { if (generation === factoryGeneration) busy.value = false; }
}
function stageStatus(stage: VisionStage, status: VisionReceiptStatus): string {
  const job = jobs.value.find(item => item.stage === stage);
  return job ? jobLabels[job.status] : status === 'succeeded' ? t('quality.vision.completed') : status === 'failed' ? t('quality.vision.processingFailed') : t('quality.vision.pending');
}
function canEnqueue(stage: VisionStage): boolean {
  const recipe = availableRecipe.value;
  if (!draft.value || !recipe || !recipe.stage_input_hashes?.[stage] || projectLoading.value || submitting.value || jobs.value.some(job => job.stage === stage)) return false;
  const index = executable.indexOf(stage);
  return index >= 0 && (index === 0 || plan.value?.items.some(item => item.stage === executable[index - 1] && item.status === 'succeeded') === true);
}
async function enqueue(stage: VisionStage) {
  if (!canEnqueue(stage) || !draft.value?.spec.recipe_id) return;
  const factory = props.factoryId, project = draft.value.project_id, generation = factoryGeneration;
  submitting.value = stage; actionError.value = '';
  try {
    const job = await enqueueVisionStage(factory, project, stage, draft.value.spec.recipe_id);
    if (generation !== factoryGeneration || selectedProject.value !== project) return;
    if (job.identity.factory_id !== factory || job.identity.project_id !== project) throw new Error(t('quality.vision.executionTaskDoesNotMatchThis'));
    if (job.status === 'blocked' || job.status === 'failed') ElMessage.warning(t('quality.vision.materialsOrSettingsNotReadyCheck'));
    else ElMessage.success(t('quality.vision.submittedForFactoryProcessing'));
    await loadProject();
  } catch (error) { if (generation === factoryGeneration) actionError.value = message(error); }
  finally { if (generation === factoryGeneration) submitting.value = null; }
}
watch(() => props.factoryId, loadFactory, { immediate: true });
</script>

<style scoped>
.vision-setup { margin-top: 16px; border-radius: 10px; }
.execution-details { margin-top: 20px; }
.execution-details > summary { display: flex; align-items: center; min-height: 44px; cursor: pointer; color: #1b65a8; }
.vision-resume, .section-heading { display: flex; align-items: center; justify-content: space-between; gap: 16px; }
.vision-resume { padding-bottom: 20px; border-bottom: 1px solid #edf2f7; margin-bottom: 24px; }
.resume-picker { flex: 1; max-width: 620px; }
.resume-picker label { display: block; margin-bottom: 8px; font-size: 13px; color: #7a8599; }
.resume-picker .el-select, .vision-form .el-select { width: 100%; }
.wizard-steps { list-style: none; display: flex; padding: 0; margin: 0 0 28px; gap: 24px; }
.wizard-steps li { display: flex; gap: 8px; align-items: center; color: #7a8599; font-size: 13px; }
.wizard-steps li span, .stage-number { display: inline-flex; justify-content: center; align-items: center; width: 28px; height: 28px; border-radius: 50%; background: #f4f6f9; flex-shrink: 0; }
.wizard-steps .current { color: #1b65a8; font-weight: 600; }
.wizard-steps .current span, .wizard-steps .done span { color: #fff; background: #1b65a8; }
h2 { margin: 0; font-size: 20px; line-height: 1.5; color: #1a2332; }
h3 { font-size: 15px; }
.help, .technical-details p { color: #7a8599; line-height: 1.7; font-size: 13px; }
.task-choices { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; margin: 24px 0; }
.task-choices button { cursor: pointer; text-align: left; background: #fff; border: 1px solid #dce2ea; border-radius: 10px; padding: 24px; min-height: 112px; font: inherit; color: #1a2332; }
.task-choices button:hover, .task-choices button.selected { border-color: #1b65a8; background: #f0f6fc; }
.task-choices button:focus-visible { outline: 2px solid #1b65a8; outline-offset: 3px; }
.task-choices strong, .task-choices span { display: block; }
.task-choices strong { font-size: 17px; margin-bottom: 10px; }
.task-choices span { font-size: 13px; color: #7a8599; line-height: 1.65; }
.vision-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 4px 20px; margin-top: 20px; }
.vision-form :deep(.el-input__wrapper) { min-height: 44px; }
.wizard-actions { display: flex; justify-content: flex-end; gap: 12px; padding-top: 20px; margin-top: 24px; border-top: 1px solid #edf2f7; }
.wizard-actions .el-button, .vision-resume .el-button, .next-action .el-button, .recovery-actions .el-button { min-height: 44px; margin-left: 0; }
.business-summary { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 20px; margin: 24px 0; padding: 20px; background: #f4f6f9; border-radius: 10px; }
.business-summary dt { font-size: 13px; color: #7a8599; margin-bottom: 6px; }
.business-summary dd { margin: 0; line-height: 1.7; color: #1a2332; overflow-wrap: anywhere; }
.preparation-note { margin-top: 16px; padding: 20px; background: #f4f6f9; border-radius: 10px; color: #1a2332; }
.preparation-note ul { padding-left: 20px; line-height: 1.9; margin-bottom: 0; font-size: 14px; }
.eyebrow { font-size: 12px; color: #1b65a8; margin: 0 0 4px; }
.next-action { padding: 20px; border: 1px solid #dceaf5; background: #f0f6fc; border-radius: 10px; display: flex; align-items: center; gap: 16px; flex-wrap: wrap; }
.next-action > div { flex: 1; min-width: 240px; }
.next-action p { color: #596579; line-height: 1.7; margin: 8px 0 0; font-size: 13px; }
.progress-list { list-style: none; padding: 0; margin: 24px 0; }
.progress-list li { display: flex; align-items: center; gap: 12px; padding: 12px 0; border-bottom: 1px solid #edf2f7; }
.stage-number { font-size: 12px; color: #7a8599; }
.stage-name { flex: 1; font-size: 14px; }
.daily-records { margin-top: 24px; font-size: 13px; color: #596579; line-height: 1.75; }
.technical-section { margin-top: 24px; border-top: 1px solid #edf2f7; padding-top: 12px; }
.technical-details { padding: 16px; background: #f8f9fb; border: 1px dashed #dce2ea; border-radius: 10px; overflow-wrap: anywhere; }
.technical-error { margin: 16px 0; color: #7a8599; font-size: 13px; overflow-wrap: anywhere; }
.technical-error summary { cursor: pointer; }
.action-error, .recovery-actions, .retry { margin-top: 16px; }
.field-warning { color: #b05012; font-size: 13px; }
@media (max-width: 640px) {
  .vision-form, .task-choices, .business-summary { grid-template-columns: 1fr; }
  .vision-resume, .section-heading { align-items: flex-start; flex-direction: column; }
  .resume-picker { width: 100%; }.wizard-steps { gap: 10px; }.wizard-steps li { font-size: 12px; gap: 4px; }
}
</style>
