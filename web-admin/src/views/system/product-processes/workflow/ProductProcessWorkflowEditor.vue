<template>
  <!--
    🔴 2026-09-01 owner 要求:「进入 workflow page 的时候能不能直接进入全屏状态,
    整体的界面会更加丰满一点, 空间会更加多一点」。
    实测进页面时画布只占 82% 宽 x 77% 高 —— 左边 220px 菜单, 上面 415px(顶栏 + 页头 + 工具条)。

    沉浸态 = 编辑器整块铺满视口(盖住菜单与顶栏), **默认开**。
    ⛔ 不用浏览器原生全屏 API: 它必须由用户手势触发, 进页面自动调会被浏览器拒,
       而且 Esc 退出后应用完全不知道, 状态会对不上。
    ⚠️ 盖住导航就必须给一条明确的出口 —— 右上角「退出全屏」, 并支持 Esc。
  -->
  <div
    class="workflow-editor"
    :class="{ 'is-immersive': immersive }"
    data-testid="workflow-viewport-editor"
  >
    <div class="workflow-main">
      <div class="workflow-toolbar" aria-label="Workflow 编辑工具栏">
        <div class="toolbar-status">
          <el-tag v-if="definition" :type="definition.status === 'PUBLISHED' ? 'success' : 'warning'">
            {{ definition.status === 'PUBLISHED' ? '已发布' : '草稿' }} v{{ definition.version }}
          </el-tag>
          <el-tag
            data-testid="activation-status"
            :type="activation?.enabled ? 'success' : 'info'"
          >
            {{ activation?.enabled ? `已启用 v${activation.activeDefinitionVersion}` : '未启用' }}
          </el-tag>
          <el-tag data-testid="workflow-system-classification" type="info">
            系统研判：{{ workflowClassificationLabel }}
          </el-tag>
          <!-- 「本图产出」才是这张图真正做出来的东西, 由画布研判驱动。
               归属对象(index.vue 顶部那个下拉)只是这张图的存放位置, 已降为次要信息 ——
               用户 2026-08-11 真机看到的正是这两个数在同一屏打架(研判说原料分流,
               归属对象却写着某一个成品)。 -->
          <el-tag
            v-if="terminalOutputNames.length"
            data-testid="workflow-terminal-outputs"
            type="success"
          >
            本图产出：{{ terminalOutputNames.join('、') }}
          </el-tag>
          <el-tag v-else data-testid="workflow-terminal-outputs" type="warning">
            本图产出：尚未画出终端产出
          </el-tag>
          <span v-if="dirty" class="dirty-status">● 有未保存改动</span>
          <span v-else-if="unsavedNewDefinition" class="dirty-status" data-testid="workflow-unsaved-new">● 新画布，尚未保存</span>
          <span v-else-if="definition" class="saved-status">✓ 已保存</span>
          <span class="stage-note">图定义独立保存，暂不改写现有报工运行时</span>
        </div>
        <div class="toolbar-actions">
          <el-button data-testid="add-raw-cell" :disabled="!canEdit" @click="addStandaloneRaw">+ 原料 Cell</el-button>
          <el-button :disabled="!canEdit || history.length === 0" @click="undo">撤销</el-button>
          <el-button :disabled="!productTypeId || flowNodes.length === 0" @click="fitCanvas">适应画布</el-button>
          <el-button
            type="primary"
            data-testid="save-workflow"
            :disabled="!canEdit || manualCompletenessInProgress || (!dirty && !unsavedNewDefinition)"
            :loading="saving"
            @click="saveDraftWithCompleteness"
          >{{ saveActionLabel }}</el-button>
          <!-- #12a: 发布版本 = 发布并启用当前版本 (一步); 不再有单独「启用版本」按钮 -->
          <el-tooltip :content="publishDisabledReason" :disabled="!publishDisabledReason" placement="bottom">
            <span class="disabled-action-tooltip" data-testid="publish-workflow-tooltip">
              <el-button
                data-testid="publish-workflow"
                type="success"
                :plain="publishActionCompleted"
                :disabled="!!publishDisabledReason"
                :loading="publishing"
                @click="publishWorkflow"
              >{{ publishActionLabel }}</el-button>
            </span>
          </el-tooltip>
          <!-- #12b: 版本浏览 (查看之前发布过的版本) -->
          <el-button data-testid="browse-versions" :disabled="!productTypeId" @click="openVersionDrawer">生产版本记录</el-button>
          <!--
            导出工艺与 BOM (2026-09-05)。会上被问了三次 ([14:18]/[14:48]/[28:07]):
            「好多客户他是要一个这种 Excel 表格, 自己作为线下的存档备份」。
            画布对**维护**是好的, 但对**核对和存档**不是 —— 演示时就出现过找不到某项配置在哪。
            ⛔ 只读投影, 不接受回写: 会上还提过「再复制一个模块」, 那会做出两份可编辑的配方。
          -->
          <el-button
            data-testid="export-workflow-bom"
            :disabled="!productTypeId"
            :loading="exportingBom"
            @click="exportWorkflowBomToExcel"
          >导出Excel</el-button>
          <el-button
            v-if="activation?.enabled"
            data-testid="deactivate-workflow"
            type="danger"
            plain
            :disabled="!canEdit"
            :loading="activationChanging"
            @click="deactivateWorkflow"
          >{{ workflowText('production.workflow_apply.deactivate') }}</el-button>
          <!--
            🔴 全屏开关排在工具栏**行内最后**, ⛔ 不再 position:absolute。
            2026-09-01 owner 实拍: 绝对定位的「⤢ 全屏」正好压在「生产版本记录」上 ——
            绝对定位不占位, 所以它跟工具栏右端的按钮必然会随宽度变化互相盖。
            排进 flex 行里, 重叠在物理上不可能发生, 并且它仍在 .workflow-main 内,
            全屏态下照样是那条鼠标出口。
          -->
          <button
            v-if="immersive"
            type="button"
            class="workflow-immersive-exit"
            data-testid="workflow-immersive-exit"
            title="退出全屏（Esc）"
            @click="immersive = false"
          >⤢ 退出全屏</button>
          <button
            v-else
            type="button"
            class="workflow-immersive-enter"
            data-testid="workflow-immersive-enter"
            title="全屏编辑"
            @click="immersive = true"
          >⤢ 全屏</button>
        </div>
      </div>

      <el-alert
        v-if="unitReviewPending"
        class="unit-review-alert"
        type="warning"
        :closable="false"
        show-icon
        :title="workflowText('production.workflow_apply.unit_review_republish')"
      />

      <el-alert
        v-if="editingEnabledWorkflow && dirty"
        class="workflow-auto-fork-alert"
        data-testid="workflow-auto-fork-notice"
        type="info"
        :closable="false"
        show-icon
        :title="workflowText('production.workflow_apply.updating_configuration')"
      >
        {{ workflowText('production.workflow_apply.update_plan_behavior') }}
      </el-alert>

      <el-alert
        v-if="publishBindingErrors.length > 0"
        class="workflow-validation-alert"
        type="error"
        :closable="false"
        show-icon
      >
        <template #title>
          {{ workflowText('production.workflow_apply.sku_missing_title', { count: publishBindingErrors.length }) }}
        </template>
        <template #default>
          <span>{{ workflowText('production.workflow_apply.sku_missing_body') }}</span>
          <el-button link type="danger" @click="focusFirstPublishBindingError">{{ workflowText('production.workflow_apply.sku_missing_locate') }}</el-button>
        </template>
      </el-alert>

      <!--
        版本状态合并条 (2026-08-11)。原先这里是三条独立的 BOM 横幅 + 一条工艺草稿横幅,
        纵向堆叠能吃掉画布上方一大块; 同一个产品还会同时命中两条并互相矛盾
        (F006 实撞: 「拓扑成品D 草稿 v7 尚未生效, 生产仍使用生效版 v5」与
         「拓扑成品D 暂未读取到生效 BOM」同屏)。
        现在: 一行摘要, 需要动手时才默认展开; 每个产品一行, 版本号全部带归属前缀。
      -->
      <div
        v-if="bomVersionLines.length > 0 || pendingAnchorMove || (definition?.status === 'DRAFT' && activation?.enabled)"
        class="version-status-strip"
        :class="{ 'is-actionable': bomVersionNeedsAction }"
        data-testid="workflow-version-status"
      >
        <button
          type="button"
          class="version-status-summary"
          data-testid="workflow-version-status-toggle"
          @click="toggleBomVersionPanel"
        >
          <span class="version-status-dot" aria-hidden="true"></span>
          <span v-if="definition?.status === 'DRAFT' && activation?.enabled" class="version-chip">
            {{ workflowText('production.workflow_apply.version_summary', { draft: definition.version, active: activation.activeDefinitionVersion }) }}
          </span>
          <template v-if="previewingVersion === null">
            <span v-for="line in bomVersionLines" :key="line.productId" class="version-chip">
              {{ line.productName }}：<template v-if="line.activeVersion == null && line.draftVersion != null">{{ bomDraftStatus(line.draftVersion) }}</template>
              <template v-else-if="line.activeVersion == null">{{ workflowText('production.workflow_apply.no_bom') }}</template>
              <template v-else>BOM v{{ line.activeVersion }}<template v-if="line.draftVersion != null"> → {{ workflowText('production.workflow_apply.bom_draft', { version: line.draftVersion }) }}</template></template>
            </span>
          </template>
          <span v-if="pendingAnchorMove" class="version-chip version-chip--move">
            {{ anchorSuggestion.summary }}
          </span>
          <span class="version-status-more">{{ bomVersionPanelOpen ? workflowText('production.workflow_apply.collapse') : workflowText('production.workflow_apply.details') }}</span>
        </button>

        <div v-if="bomVersionPanelOpen" class="version-status-detail">
          <p v-if="definition?.status === 'DRAFT' && activation?.enabled" class="version-status-row">
            <strong>{{ workflowText('production.workflow_apply.workflow_label') }}</strong>
            {{ workflowText('production.workflow_apply.version_detail', { draft: definition.version, active: activation.activeDefinitionVersion }) }}
          </p>
          <!--
            逐产品那几行已经挂到对应成品 Cell 的气泡上(离要动手的地方更近)。
            这里保留同样的行, 但只作为**总览**: 画布可能滚动到看不见某个 Cell,
            顶部仍要能一眼看全。⛔ 不是重复 —— 气泡管「就近告诉你」, 这里管「不漏」。
          -->
          <p
            v-for="line in bomVersionLines"
            :key="line.productId"
            class="version-status-row"
            data-testid="workflow-version-status-row"
          >
            <strong>{{ line.productName }}</strong>
            {{ bomVersionLineText(line) }}
            <el-button
              v-if="line.notice"
              link
              type="primary"
              :loading="activatingBomDraft"
              data-testid="bom-draft-activate"
              @click="activateBomDraft(line.notice)"
            >
              {{ bomDraftAction }} →
            </el-button>
          </p>
          <p v-if="pendingAnchorMove" class="version-status-row" data-testid="pending-anchor-move">
            <strong>{{ anchorSuggestion.label }}</strong>
            {{ anchorSuggestion.detail }}
          </p>
          <p class="version-status-hint">{{ bomVersionHint }}</p>
        </div>
      </div>

      <el-alert
        v-if="workflowBomSyncPreflight"
        class="workflow-bom-alert"
        data-testid="workflow-bom-sync-preflight"
        :type="workflowBomSyncBlocked ? 'error' : 'success'"
        :closable="false"
        show-icon
        :title="workflowBomSyncStatusTitle(workflowBomSyncPreflight, workflowText)"
      >
        <template v-if="workflowBomSyncBlocked" #default>
          <ul>
            <li
              v-for="issue in workflowBomSyncIssues"
              :key="[issue.code, issue.repairProductTypeId, issue.materialTypeId, issue.processNodeId, issue.field].join(':')"
            >
              {{ bomIssueText(issue) }}
              <span v-if="issue.action">（{{ issue.action }}）</span>
              <el-button
                v-if="canEdit && issue.code === 'BOM_SUBSTITUTE_CYCLE' && issue.repairProductTypeId && issue.processNodeId && issue.materialTypeId"
                link
                type="primary"
                size="small"
                data-testid="repair-substitute-cycle"
                :disabled="dirty || openingSubstituteCycle || repairingSeasoning || publishing"
                @click="openSubstituteCycleEditor(issue)"
              >{{ workflowText('production.workflow_apply.substitute_cycle_repair') }}</el-button>
              <el-button
                v-else-if="canEdit && issue.repairProductTypeId && issue.repairActionLabel"
                link
                type="danger"
                size="small"
                data-testid="repair-seasoning-binding"
                :disabled="repairingSeasoning || publishing"
                @click="repairInvalidSeasoning(issue)"
              >{{ issue.repairActionLabel }}</el-button>
            </li>
          </ul>
        </template>
        <template v-else-if="workflowBomSyncPreflight.classification === 'AUTO_MIGRATABLE'" #default>
          {{ workflowText('production.workflow_apply.preflight_migration_body') }}
        </template>
        <template v-else-if="definition?.status === 'DRAFT' && activation?.enabled" #default>
          {{ workflowText('production.workflow_apply.preflight_version_body', { draft: definition.version, active: activation.activeDefinitionVersion }) }}
        </template>
      </el-alert>

      <div ref="canvasRef" class="canvas-shell" :class="{ 'is-connecting': !!connectingFromKind }" v-loading="loading">
        <WorkflowCompletenessBadge
          v-if="completenessInput"
          v-model:open="completenessOpen"
          :issues="completenessIssues"
          :groups="completenessGroups"
          :state="completenessState"
          @locate="locateCompletenessIssue"
          @retry="refreshCompleteness"
        />
        <!-- #12b: 历史版本预览横幅 (只读, 不会自动保存覆盖草稿) -->
        <div v-if="previewingVersion !== null" class="version-preview-bar" data-testid="version-preview-bar">
          <span>正在预览生产历史版本 <strong>v{{ previewingVersion }}</strong>（只读，不会覆盖当前配置）</span>
          <span v-if="bomHistoryNotice" class="version-preview-notice" data-testid="bom-history-notice">{{ bomHistoryNotice }}</span>
          <el-button size="small" type="primary" @click="restorePreviewAsDraft">用此版本更新当前配置</el-button>
          <el-button size="small" @click="exitVersionPreview">退出预览</el-button>
        </div>
        <div
          v-if="!productTypeId && catalogLoading"
          data-testid="workflow-product-loading"
          aria-busy="true"
          aria-live="polite"
        >
          <el-skeleton :rows="5" animated />
          <span>正在加载目标产品与 Workflow…</span>
        </div>
        <el-empty v-else-if="!productTypeId" description="请先选择产品" :image-size="90" />
        <VueFlow
          v-else
          id="product-process-workflow"
          data-testid="workflow-canvas"
          v-model:nodes="flowNodes"
          v-model:edges="flowEdges"
          :class="['workflow-canvas', {
            'is-batch-selecting': interactionMode === 'SELECT',
            'is-pair-focus': effectiveFocusIds !== null,
          }]"
          :min-zoom="0.35"
          :max-zoom="1.8"
          :pan-on-drag="interactionMode === 'PAN' ? true : [1, 2]"
          :selection-key-code="canEdit && interactionMode === 'SELECT' ? true : false"
          multi-selection-key-code="Control"
          :selection-mode="SelectionMode.Partial"
          :zoom-on-scroll="true"
          :prevent-scrolling="true"
          :zoom-on-pinch="true"
          :nodes-draggable="canEdit"
          :nodes-connectable="canEdit"
          :snap-to-grid="true"
          :snap-grid="[16, 16]"
          :connection-radius="32"
          :is-valid-connection="isValidConnection"
          :default-viewport="definition?.viewport || { x: 0, y: 0, zoom: 1 }"
          @connect="onConnect"
          @connect-start="onConnectStart"
          @connect-end="onConnectEnd"
          @edge-click="onEdgeClick"
          @node-click="onNodeClick"
          @pane-click="onPaneClick"
          @node-drag-start="onNodeDragStart"
          @node-drag="onNodeDrag"
          @node-drag-stop="onNodeDragStop"
          @selection-end="onSelectionEnd"
          @viewport-change-end="onViewportChangeEnd"
        >
          <Background :gap="16" pattern-color="#dce8f3" />
          <Controls />

          <!--
            特殊产出(副产/回料)与普通物料 Cell 共用**同一个** WorkflowMaterialNode:
            props 从一个共享对象 v-bind 下去, ⛔ 不复制第二份 prop 清单(形态 D)。
            差别只有外壳: 特殊产出套一层融合窄条, 固定贴在产出它的工序 Cell 下方(§6)。
          -->
          <template #node-material="slotProps">
            <WorkflowFusedStrip
              v-if="isSpecialOutputNode(slotProps)"
              side="below"
              :tone="slotProps.data.isRework
                ? 'rework'
                : slotProps.data.isDefective ? 'defective' : 'byproduct'"
              :testid="`special-output-strip-${slotProps.id}`"
              :badge="slotProps.data.isRework
                ? (reworkPairOf(slotProps.id)?.label ?? '回')
                : slotProps.data.isDefective ? '不' : '副'"
              :badge-color="slotProps.data.isRework ? reworkPairOf(slotProps.id)?.color : undefined"
              :owner-width="FUSED_PROCESS_OWNER_WIDTH"
              :owner-offset="fusedBelowOffsetFor(slotProps.id)"
              :collapsed="isFusedCollapsed(slotProps.id)"
              :eyebrow="specialOutputEyebrow(slotProps.data)"
              :title="slotProps.data.name || '未命名'"
              :summary="specialOutputSummary(slotProps.id, slotProps.data)"
              :full-label="specialOutputFullLabel(slotProps.id, slotProps.data)"
              @toggle="toggleFusedCollapsed(slotProps.id)"
              @mouseenter="slotProps.data.isRework ? focusReworkWhole(slotProps.id) : undefined"
              @mouseleave="slotProps.data.isRework ? focusReworkWhole(null) : undefined"
            >
              <template #handles>
                <Handle type="target" :position="Position.Left" id="input" />
                <Handle type="source" :position="Position.Right" id="output" />
              </template>
              <WorkflowMaterialNode
                v-bind="materialNodeProps(slotProps)"
                :rework-target-count="reworkTargetCountFor(slotProps.id)"
                @add-next="openAddProcess(slotProps.id)"
                @select-raw-sku="(skuId: string) => selectRawSku(slotProps.id, skuId)"
                @select-sku="(skuId: string) => selectMaterialSku(slotProps.id, skuId)"
                @select-byproduct-sku="(materialTypeId: string) => selectByproductSku(slotProps.id, materialTypeId)"
                @quick-mark-byproduct="() => openByproductQuickMark(slotProps.id)"
                @activate-bom-draft="() => activateBomDraft(bomStatusBySku[slotProps.data.skuId]?.notice)"
                @edit-sku="openQuickEditSku(slotProps.id)"
                @configure-rework="() => openReworkDrawer(slotProps.id)"
                @delete="removeNode(slotProps.id)"
              />
            </WorkflowFusedStrip>
            <WorkflowMaterialNode
              v-else
              :kind="slotProps.data.kind"
              :data="slotProps.data"
              :selected="slotProps.selected"
              :can-write="canEdit"
              :connecting-from-kind="connectingFromKind"
              :raw-material-options="rawMaterialOptions"
              :raw-material-segments="rawMaterialSegments"
              :excluded-raw-material-ids="usedRawMaterialIdsExcept(slotProps.id)"
              :bom-raw-material-ids="bomRawMaterialIdList"
              :semi-options="semiFinishedSkuOptions"
              :finished-options="finishedGoodSkuOptions"
              :byproduct-options="byproductMaterialOptions"
              :unit-error="unitIssueForNode(slotProps.id)"
              :validation-error="publishBindingErrorForNode(slotProps.id)"
              :validation-attention="publishBindingAttentionNodeIds.has(slotProps.id)"
              :bom-status-text="bomBubbleNeedsAction(bomStatusBySku[slotProps.data.skuId])
                ? bomBubbleText(bomStatusBySku[slotProps.data.skuId]) : ''"
              :bom-status-can-activate="!!bomStatusBySku[slotProps.data.skuId]?.notice"
              :bom-status-activating="activatingBomDraft"
              @add-next="openAddProcess(slotProps.id)"
              @select-raw-sku="(skuId) => selectRawSku(slotProps.id, skuId)"
              @select-sku="(skuId) => selectMaterialSku(slotProps.id, skuId)"
              @select-byproduct-sku="(materialTypeId) => selectByproductSku(slotProps.id, materialTypeId)"
              @quick-mark-byproduct="() => openByproductQuickMark(slotProps.id)"
              @activate-bom-draft="() => activateBomDraft(bomStatusBySku[slotProps.data.skuId]?.notice)"
              @edit-sku="openQuickEditSku(slotProps.id)"
              @delete="removeNode(slotProps.id)"
            />
          </template>

          <template #node-process="slotProps">
            <WorkflowProcessNode
              :rework-pairs="reworkPairsOnProcess(slotProps.id)"
              :active-pair-label="activePairLabelOn(slotProps.id)"
              @toggle-pair="(reworkNodeId: string) => toggleReworkPairPin(slotProps.id, reworkNodeId)"
              @configure-time-limit="openTimeLimitDrawer(slotProps.id)"
              :check-port-id="completenessTarget?.nodeId === slotProps.id ? completenessTarget.portId : null"
              :data="slotProps.data"
              :selected="slotProps.selected"
              :can-write="canEdit"
              :connecting-from-kind="connectingFromKind"
              :semi-options="semiFinishedSkuOptions"
              :finished-options="finishedGoodSkuOptions"
              :sku-specifications="skuSpecifications"
              :allow-add-input="true"
              @update="(patch) => updateProcessData(slotProps.id, patch)"
              @add-input="addInputToProcess(slotProps.id)"
              @add-output="addOutputToProcess(slotProps.id)"
              @add-special-output="openSpecialOutputChooser(slotProps.id)"
              @select-output="(portId, skuId) => selectOutputSku(slotProps.id, portId, skuId)"
              @remove-output="(portId) => removeOutputPort(slotProps.id, portId)"
              @edit-process="openQuickEditProcess(slotProps.id)"
              @delete="removeNode(slotProps.id)"
            />
          </template>

          <!-- BOM 浮层 cell(辅料/包材) —— 只读投影, 不属于工艺定义(见 bomOverlay.ts 顶部注释) -->
          <template #node-bomAuxiliary="slotProps">
            <WorkflowAuxiliaryNode
              :id="slotProps.id"
              :data="slotProps.data"
              :can-write="canEdit"
              :collapsed="collapsedAuxProcessIds.has(slotProps.data.processNodeId)"
              @add-row="openAuxiliaryEditor(slotProps.data.processNodeId)"
              @open-row-detail="(rowId: string) => openBomDetail('auxiliary', slotProps.data.processNodeId, rowId)"
              @open-detail="openBomDetail('auxiliary', slotProps.data.processNodeId)"
              @set-collapsed="(next: boolean) => toggleFusedCollapsed(slotProps.data.processNodeId, next)"
            />
          </template>
          <template #node-bomPackaging="slotProps">
            <WorkflowPackagingNode
              :id="slotProps.id"
              :data="slotProps.data"
              :can-write="canEdit"
              :collapsed="isFusedCollapsed(slotProps.id)"
              @add-row="openPackagingEditor(slotProps.data.outputNodeId)"
              @open-row-detail="(rowId: string) => openBomDetail('packaging', slotProps.data.outputNodeId, rowId)"
              @set-collapsed="() => toggleFusedCollapsed(slotProps.id)"
            />
          </template>
        </VueFlow>

    <WorkflowSpecialOutputChooser
      v-model:visible="specialOutputChooserVisible"
      @choose="chooseSpecialOutput"
    />
    <WorkflowTimeLimitConfigDrawer
      v-if="timeLimitDrawerNodeId"
      :visible="timeLimitDrawerVisible"
      :can-write="canEdit"
      :process-name="String((timeLimitDrawerNode?.data as Record<string, unknown>)?.processName || '')"
      :ports="timeLimitDrawerPorts"
      @update:visible="closeTimeLimitDrawer"
      @save="saveTimeLimits"
    />

    <WorkflowReworkConfigDrawer
      v-if="reworkDrawerNodeId"
      :visible="reworkDrawerVisible"
      :can-write="canEdit"
      :context="reworkDrawerContext"
      :name="String((reworkDrawerNode?.data as Record<string, unknown>)?.name || '')"
      :sku-id="String((reworkDrawerNode?.data as Record<string, unknown>)?.skuId || '')"
      :unit="String((reworkDrawerNode?.data as Record<string, unknown>)?.baseUnit || 'kg')"
      :semi-options="semiFinishedSkuOptions"
      :finished-options="finishedGoodSkuOptions"
      :unit-options="reworkUnitOptions"
      :locked-target-id="focusLockedTargetId"
      @update:visible="closeReworkDrawer"
      @hover-target="onReworkHoverTarget"
      @toggle-locate="onReworkToggleLocate"
      @create-sku="onReworkCreateSku"
      @save="saveReworkConfig"
    />

        <div
          :class="['canvas-floating-tools', { 'is-batch-selecting': interactionMode === 'SELECT' }]"
          data-testid="canvas-floating-tools"
        >
          <div class="canvas-tool-actions">
            <el-button-group>
            <el-button
              :type="interactionMode === 'PAN' ? 'primary' : 'default'"
              @click="interactionMode = 'PAN'"
            >拖动画布</el-button>
            <el-button
              :type="interactionMode === 'SELECT' ? 'primary' : 'default'"
              :disabled="!canEdit"
              @click="interactionMode = 'SELECT'"
            >批量选择</el-button>
            </el-button-group>
            <el-tooltip
              content="自动整理 Cell 位置"
              placement="bottom"
              :show-after="500"
              :hide-after="0"
              :enterable="false"
            >
              <el-button
                :disabled="!canEdit || flowNodes.length === 0"
                @click="handleAutoLayout"
              >自动布局</el-button>
            </el-tooltip>
          </div>
          <div v-if="interactionMode === 'SELECT'" class="batch-selection-guide" data-testid="batch-selection-guide">
            <strong>批量选择模式</strong>
            <span>空白处按住左键拖框，碰到 Cell 即选中</span>
            <span class="batch-selection-shortcut">按住 Ctrl 再框选，可追加选择</span>
            <div v-if="selectedSelectionCount > 0" class="batch-selection-result">
              <span class="batch-selection-count">
                已选 {{ selectedCellCount }} 个 Cell<span v-if="selectedEdgeCount > 0">、{{ selectedEdgeCount }} 条线</span>
              </span>
              <el-button
                size="small"
                type="danger"
                plain
                data-testid="delete-selected-cells"
                @click="removeSelectedElements"
              >删除已选内容</el-button>
            </div>
          </div>
        </div>

        <!-- #9: 选中连线时浮出可见删除入口 (不只靠 Delete 键; 防呆) -->
        <div v-if="selectedEdgeId && canEdit" class="edge-delete-bar">
          <span>已选中一条连线</span>
          <el-button size="small" type="danger" @click="removeEdgeById(selectedEdgeId)">删除连线</el-button>
          <el-button size="small" text @click="clearEdgeSelection">取消</el-button>
        </div>

        <div v-if="productTypeId && flowNodes.length === 0 && !loading" class="empty-canvas-action">
          <el-empty :description="emptyCanvasDescription">
            <el-button v-if="canEdit" type="primary" @click="addStandaloneRaw">添加第一个原料 Cell</el-button>
          </el-empty>
        </div>

        <section
          class="workflow-ai-dock"
          :class="{ 'is-collapsed': aiCollapsed }"
          aria-label="Workflow AI 助手"
          data-testid="workflow-ai-canvas-composer"
        >
          <div class="workflow-ai-dock__header">
            <div class="workflow-ai-dock__identity">
              <span class="workflow-ai-dock__spark" aria-hidden="true">✦</span>
              <strong>Workflow AI</strong>
              <span>{{ aiContextLabel }}</span>
            </div>
            <el-button
              text
              size="small"
              :aria-expanded="!aiCollapsed"
              aria-controls="workflow-ai-composer"
              @click="aiCollapsed = !aiCollapsed"
            >{{ aiCollapsed ? '展开' : '收起' }}</el-button>
          </div>
          <div id="workflow-ai-composer" v-show="!aiCollapsed" class="workflow-ai-dock__composer">
            <WorkProcessAIChatPanel
              v-if="factoryId && canUseCanvasAi"
              :key="`${factoryId}:${productTypeId}`"
              :factory-id="factoryId"
              :product-type-id="productTypeId"
              :endpoint="`/${factoryId}/config/v2/ai/chat`"
              module-code="product_process_workflow_config"
              title="Workflow AI 助手"
              :disabled="!canApplyAiDraft"
              :check-disabled="loading || workflowSecretRestricted || !currentLoadedIdentity()"
              :context="selectedNodeContext"
              :context-label="aiContextLabel"
              :preview-spec="previewWorkflowSpec"
              :apply-spec="applyWorkflowAIDraft"
              @apply-draft="applyWorkflowAIDraft"
            />
            <p v-else-if="factoryId" class="workflow-ai-dock__permission" data-testid="workflow-ai-permission-notice">
              {{ i18n.global.t('production.workflow_ai.permission_required') }}
            </p>
          </div>
        </section>
      </div>
    </div>

    <!--
      副产就地标记 —— 替掉「去『仓库 → 物料档案』勾一下」那条 dead-end。
      那条路当时不只是把用户支走, 它**走不通**: updateMaterialType 漏了 setIsByproduct,
      勾完回来下拉还是空的。后端已在同 PR 修; 这里让这一步不必换页面。
    -->
    <el-dialog
      v-model="byproductMarkVisible"
      title="标记为副产"
      width="520px"
      append-to-body
      data-testid="byproduct-quick-mark-dialog"
    >
      <el-alert
        type="info"
        :closable="false"
        show-icon
        title="选一个物料，把它标记成「副产（生产产出，无采购来源）」，标记后直接选入当前 Cell。"
      />
      <el-input
        v-model="byproductMarkKeyword"
        class="byproduct-mark-search"
        placeholder="按编码或名称筛选"
        clearable
      />
      <el-radio-group v-model="byproductMarkSelectedId" class="byproduct-mark-list">
        <el-radio
          v-for="item in byproductMarkFiltered"
          :key="item.id"
          :value="item.id"
          class="byproduct-mark-item"
        >
          {{ item.code ? `${item.code} — ` : '' }}{{ item.name }} · {{ item.unit || '-' }}
        </el-radio>
      </el-radio-group>
      <p v-if="byproductMarkFiltered.length === 0" class="byproduct-mark-empty">
        没有匹配的物料。副产必须先存在于原料档案里；若确实没有这个物料，请先在「仓储管理 → 原料类型字典」建档。
      </p>
      <template #footer>
        <el-button @click="byproductMarkVisible = false">取消</el-button>
        <el-button
          type="primary"
          :disabled="!byproductMarkSelectedId"
          :loading="byproductMarkSubmitting"
          data-testid="byproduct-quick-mark-confirm"
          @click="confirmByproductQuickMark"
        >标记并选入</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="processDialogVisible" title="增加后续工序" width="480px" destroy-on-close>
      <el-form label-width="90px">
        <el-form-item label="上游物料">
          <el-tag>{{ sourceMaterialLabel }}</el-tag>
        </el-form-item>
        <el-form-item label="工序来源">
          <el-radio-group v-model="processCreateMode">
            <el-radio-button label="existing">选择已有工序</el-radio-button>
            <el-radio-button label="create">现场创建工序</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <el-form-item v-if="processCreateMode === 'existing'" label="选择工序" required>
          <el-select
            v-model="selectedWorkProcessId"
            filterable
            placeholder="选择工序（支持拼音首字母搜索）"
            style="width: 100%"
            :filter-method="handleWorkProcessFilter"
            @visible-change="handleWorkProcessVisibleChange"
          >
            <el-option
              v-for="process in filteredWorkProcessOptions"
              :key="process.id"
              :label="process.processCategory ? `${process.processName} · ${process.processCategory}` : process.processName"
              :value="process.id"
            />
          </el-select>
        </el-form-item>

        <template v-else>
          <el-form-item label="工序名称" required>
            <el-input v-model="newProcessForm.name" placeholder="例：真空封口" data-testid="new-process-name" />
          </el-form-item>
          <el-form-item label="工序类别" required>
            <el-select
              v-model="newProcessForm.processCategory"
              filterable
              placeholder="从工序类别字典选择"
              style="width: 100%"
              data-testid="new-process-category"
            >
              <el-option v-for="category in workProcessCategories" :key="category" :label="category" :value="category" />
            </el-select>
          </el-form-item>
          <!-- #13 相似检测防重: 有相似工序时提示复用, 不硬禁创建 -->
          <el-alert
            v-if="similarProcesses.length"
            type="warning"
            :closable="false"
            show-icon
            data-testid="similar-process-warn"
            class="similar-proc-alert"
          >
            <div style="margin-bottom: 4px;">已有相似工序，避免重复创建：</div>
            <div class="similar-proc-list">
              <el-button
                v-for="p in similarProcesses"
                :key="p.id"
                link
                type="primary"
                size="small"
                @click="reuseSimilarProcess(p)"
              >复用「{{ p.processName }}」</el-button>
            </div>
          </el-alert>
          <el-alert type="info" :closable="false" title="投入单位继承上游物料；产出单位由所选半成品或成品 SKU 自动带入。" />
          <el-form-item label="产出类型">
            <el-radio-group v-model="newProcessForm.outputKind">
              <el-radio-button label="SEMI_FINISHED">半成品</el-radio-button>
              <el-radio-button label="FINISHED_GOOD">成品</el-radio-button>
            </el-radio-group>
          </el-form-item>
        </template>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        title="确认后会根据工序的默认产出类型，自动生成工序 Cell、产出 Cell 和两条连接。"
      />
      <template #footer>
        <el-button @click="processDialogVisible = false">取消</el-button>
        <el-button
          v-if="processCreateMode === 'existing'"
          type="primary"
          :disabled="!selectedWorkProcessId"
          @click="confirmAddProcess"
        >确认增加</el-button>
        <el-button
          v-else
          type="primary"
          :loading="creatingProcess"
          :disabled="!newProcessForm.name.trim() || !newProcessForm.processCategory"
          @click="confirmCreateAndAddProcess"
        >创建并增加</el-button>
      </template>
    </el-dialog>

    <!--
      联产图上「这份辅料算在哪个成品头上」。
      ⛔ 它不是一道门禁, 是一次**提问** —— 旧行为是弹一句警告然后什么都不做,
         而归属定不出来的唯一常见原因就是这张图产出多个成品(那是合法配置, 不是错误)。
    -->
    <el-dialog
      v-model="auxOwnerPickerVisible"
      title="这份辅料算在哪个成品上？"
      width="460px"
      append-to-body
      destroy-on-close
      data-testid="aux-owner-picker"
    >
      <p class="aux-owner-lead">
        这道工序往下能走到多个成品，辅料用量要记在其中一个成品的 BOM 上。选完就直接进配料表。
      </p>
      <el-radio-group v-model="auxOwnerPickerChoice" class="aux-owner-options">
        <el-radio
          v-for="skuId in auxOwnerPickerCandidates"
          :key="skuId"
          :value="skuId"
          :data-testid="`aux-owner-${skuId}`"
        >{{ skuOptions.find((option) => option.id === skuId)?.name || skuId }}</el-radio>
      </el-radio-group>
      <template #footer>
        <el-button @click="auxOwnerPickerVisible = false">取消</el-button>
        <el-button
          type="primary"
          :disabled="!auxOwnerPickerChoice"
          data-testid="aux-owner-confirm"
          @click="confirmAuxOwner"
        >继续</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="skuDialogVisible" title="现场创建半成品 SKU" width="500px" destroy-on-close>
      <el-form label-width="90px">
        <el-form-item label="半成品名称" required>
          <el-input v-model="skuForm.name" placeholder="例：红烧熟制后猪蹄" />
        </el-form-item>
        <el-form-item label="基本单位" required>
          <UnitSelect
            v-model="skuForm.unit"
            :factory-id="factoryId"
            placeholder="选择或搜索基本单位"
            :clearable="false"
          />
        </el-form-item>
      </el-form>
      <el-alert
        type="info"
        :closable="false"
        title="确认时先检查同名 SKU；发现重复会直接复用已有 SKU，不会重复创建。"
      />
      <template #footer>
        <el-button @click="skuDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="creatingSku" @click="confirmCreateSku">确认并绑定</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="quickEditVisible" title="快捷修改 SKU" width="480px" destroy-on-close>
      <el-alert
        type="warning"
        :closable="false"
        title="这里修改的是 SKU 主数据，会同步影响其它使用该 SKU 的页面；历史计划仍保留原快照。"
        style="margin-bottom: 16px"
      />
      <el-form label-width="90px">
        <el-form-item label="SKU 名称" required>
          <el-input v-model="quickEditForm.name" maxlength="100" />
        </el-form-item>
        <el-form-item label="基本单位" required>
          <UnitSelect
            v-model="quickEditForm.unit"
            :factory-id="factoryId"
            placeholder="选择或搜索基本单位"
            :clearable="false"
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="quickEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="quickEditSaving" @click="saveQuickEditSku">保存主数据</el-button>
      </template>
    </el-dialog>

    <el-dialog v-model="processEditVisible" title="快捷编辑工序" width="560px" destroy-on-close>
      <el-alert
        type="warning"
        :closable="false"
        title="这里修改的是工序主数据；投入与产出单位由各 Cell 绑定的 SKU 决定，不属于工序。"
        style="margin-bottom: 16px"
      />
      <el-form label-width="120px" data-testid="process-edit-form">
        <el-form-item label="工序名称" required>
          <el-input v-model="processEditForm.processName" maxlength="100" />
        </el-form-item>
        <el-form-item label="工序类别" required>
          <el-select
            v-model="processEditForm.processCategory"
            filterable
            placeholder="从工序类别字典选择"
            style="width: 100%"
            data-testid="edit-process-category"
          >
            <el-option v-for="category in workProcessCategories" :key="category" :label="category" :value="category" />
          </el-select>
        </el-form-item>
        <el-form-item label="当前产出类型" required>
          <el-radio-group v-model="processEditForm.defaultOutputMaterialKind">
            <el-radio-button label="SEMI_FINISHED">半成品</el-radio-button>
            <el-radio-button label="FINISHED_GOOD">成品</el-radio-button>
          </el-radio-group>
        </el-form-item>
        <el-form-item label="是否需要投入">
          <el-switch v-model="processEditForm.needsInput" active-text="需要" inactive-text="不需要" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="processEditVisible = false">取消</el-button>
        <el-button type="primary" :loading="processEditSaving" data-testid="save-process-edit" @click="saveQuickEditProcess">保存</el-button>
      </template>
    </el-dialog>

    <!-- #Task6: 辅料编辑弹窗 —— 直接复用既有 SeasoningBindingDialog, 不新建编辑面 -->
    <SeasoningBindingDialog
      v-model="auxDialogVisible"
      :can-write="canEdit"
      :factory-id="auxDialogFactoryId"
      :recipe-id="auxDialogRecipeId"
      :process="auxDialogProcess"
      :binding="auxDialogBinding"
      :materials="bomOverlayMaterials"
      :substitute-relations="auxDialogSubstituteRelations"
      :revision="auxDialogRevision"
      @saved="onAuxDialogSaved"
    />

    <!-- #Task1(2026-08-05 bom-canvas-phase3-2): 画布上的包材编辑弹窗, 不再依赖 BOM 抽屉 -->
    <PackagingBindingDialog
      v-model="packagingDialogVisible"
      :can-write="canEdit"
      :factory-id="packagingDialogFactoryId"
      :recipe-id="packagingDialogRecipeId"
      :output-name="packagingDialogOutputName"
      :product-type-id="packagingDialogProductTypeId"
      :base-unit="packagingDialogBaseUnit"
      :row="packagingDialogRow"
      :materials="bomOverlayPackagingMaterials"
      :substitute-relations="packagingDialogSubstituteRelations"
      @saved="onPackagingDialogSaved"
    />

    <!--
      只读 BOM 明细抽屉 (2026-09-09) —— 点辅料/包材行的**唯一**落点。

      ⚠️ 刻意用原生 div + v-if, 不用 el-drawer: 理由与下面那个原料关系弹窗完全相同 ——
         el-drawer 在 shallowMount 下是 stub, 槽内容压根不渲染, 于是只读用户到底看到了
         什么就只能靠状态变量推断。v-if 让断言拿到的是**渲染结果**。
      🔴 「进入编辑」按钮 v-if="canEdit": 只读用户根本没有这颗按钮可点; 即便被绕过,
         beginEditingBomDetail 与两个写入口第一行的 canEdit 闸仍各挡一道。
    -->
      <dialog v-if="bomDetailVisible" ref="bomDetailDialogRef" class="bom-detail-mask" data-testid="bom-detail-mask"
        aria-modal="true" :aria-label="bomDetailContext?.title || workflowText('production.workflow_apply.detail')" @click.self="closeBomDetail()">
        <div
          ref="bomDetailPanelRef"
          class="bom-detail-panel"
          role="document"
          tabindex="-1"
          :aria-label="bomDetailContext?.title || workflowText('production.workflow_apply.detail')"
          data-testid="bom-detail-panel"
        >
        <div class="bom-detail-head">
          <div>
            <div class="bom-detail-eyebrow">{{ bomDetailContext?.kind === 'packaging' ? workflowText('production.workflow_apply.packaging_readonly') : workflowText('production.workflow_apply.auxiliary_readonly') }}</div>
            <div class="bom-detail-title" data-testid="bom-detail-title">{{ bomDetailContext?.title }}</div>
            <div class="bom-detail-subtitle" data-testid="bom-detail-subtitle">{{ bomDetailContext?.subtitle }}</div>
          </div>
          <button type="button" class="bom-detail-close" data-testid="bom-detail-close" :aria-label="workflowText('production.workflow_apply.close_detail')" @click="closeBomDetail()">✕</button>
        </div>

        <div v-if="!bomDetailContext || bomDetailContext.rows.length === 0" class="bom-detail-empty" data-testid="bom-detail-empty">
          {{ workflowText('production.workflow_apply.empty_detail') }}
        </div>
        <ul v-else class="bom-detail-rows">
          <li
            v-for="row in bomDetailContext.rows"
            :key="row.id"
            class="bom-detail-row"
            :class="{ 'is-focused': row.id === bomDetailContext.rowId }"
            :data-testid="`bom-detail-row-${row.id}`"
          >
            <span class="bom-detail-row-name">{{ row.materialName }}</span>
            <span class="bom-detail-row-markers">
              <span
                v-for="marker in row.markers"
                :key="`${row.id}:${marker.kind}`"
                class="bom-detail-marker"
                :title="marker.title"
              >{{ marker.glyph }}</span>
            </span>
            <span class="bom-detail-row-dosage">{{ row.dosageText }}</span>
            <span v-if="row.naturalHint" class="bom-detail-row-hint">{{ row.naturalHint }}</span>
          </li>
        </ul>

        <!-- ⛔ 不要把这句写成「全部明细」: 单价/备注/替代物料仍然只在编辑弹窗里,
             这里如实说明缺什么, 而不是让用户以为看到的就是全部。 -->
        <div class="bom-detail-scope" data-testid="bom-detail-scope">
          {{ workflowText('production.workflow_apply.scope') }}
        </div>

        <div class="bom-detail-foot">
          <button type="button" class="el-button" data-testid="bom-detail-dismiss" @click="closeBomDetail()">{{ workflowText('production.workflow_apply.close') }}</button>
          <button
            v-if="canEdit"
            type="button"
            class="el-button el-button--primary"
            data-testid="bom-detail-edit"
            @click="beginEditingBomDetail"
          >{{ workflowText('production.workflow_apply.edit') }}</button>
          <span v-else class="bom-detail-readonly-hint" data-testid="bom-detail-readonly-hint">
            {{ workflowText('production.workflow_apply.read_only') }}
          </span>
        </div>
        </div>
      </dialog>

    <!--
      新增原料 Cell 的关系弹窗 (2026-08-10)。

      ⚠️ 刻意用**原生 div + v-if**, 不用 el-dialog:
      ① el-dialog 在 shallowMount 下是 stub, 槽内容压根不渲染 —— 测试就只能断言状态变量,
         而本轮已经栽过一次「CSS display 盖过 hidden 属性: 状态改了、弹窗关不掉,
         只看状态的测试全绿」。v-if 让「不存在」就是真的不在 DOM 里, 断言得到的是渲染结果。
      ② 确定/取消用原生 <button class="el-button">: 未解析组件上的 :disabled="false"
         会渲染成 disabled="false"(字符串, JS 里是真值), 原生按钮才会真的把属性摘掉。
      样式类沿用 el-button, 视觉与其余弹窗一致。

      ⛔ 不问换算系数 —— 生产用原料统一 kg, 几只一箱属于原料字典建档时的基本规格。
    -->
    <div
      v-if="rawInputDialog.visible"
      class="raw-input-mask"
      data-testid="raw-input-modal"
      @click.self="closeRawInputDialog"
    >
      <div class="raw-input-panel">
        <h3 class="raw-input-title">新增来源 Cell · {{ rawInputDialog.processName }}</h3>

        <div class="raw-input-field">
          <label class="raw-input-label">来源类型</label>
          <div class="raw-input-modes">
            <label
              class="raw-input-mode"
              :class="{ 'is-active': rawInputDialog.inputSource === 'RAW_MATERIAL' }"
            >
              <input
                v-model="rawInputDialog.inputSource"
                type="radio"
                name="workflow-input-source"
                value="RAW_MATERIAL"
                data-testid="input-source-raw"
              />
              <span>原料</span>
            </label>
            <label
              class="raw-input-mode"
              :class="{ 'is-active': rawInputDialog.inputSource === 'EXTERNAL' }"
            >
              <input
                v-model="rawInputDialog.inputSource"
                type="radio"
                name="workflow-input-source"
                value="EXTERNAL"
                data-testid="input-source-external-semi"
              />
              <span>外部半成品</span>
            </label>
          </div>
        </div>

        <div class="raw-input-field">
          <label class="raw-input-label">
            {{ rawInputDialog.inputSource === 'EXTERNAL' ? '选择外部半成品 SKU' : '选择原料 SKU' }}
          </label>
          <p
            v-if="rawInputDialog.inputSource === 'EXTERNAL'"
            class="raw-input-route-hint"
            data-testid="external-semi-route-hint"
          >
            目前支持按公斤投入外部半成品，工艺中仍需保留原料投入。
          </p>
          <el-select
            v-model="rawInputDialog.skuId"
            filterable
            :placeholder="rawInputDialog.inputSource === 'EXTERNAL'
              ? '从当前工厂启用的半成品 SKU 选择'
              : '从工厂原料档案选择'"
            style="width: 100%"
            :data-testid="rawInputDialog.inputSource === 'EXTERNAL'
              ? 'external-semi-input-sku' : 'raw-input-sku'"
          >
            <el-option
              v-for="option in rawInputDialog.inputSource === 'EXTERNAL'
                ? externalSemiInputOptions : rawMaterialOptions"
              :key="option.id"
              :label="rawInputDialog.inputSource === 'EXTERNAL'
                ? `${option.code || option.id} — ${option.name} · ${option.unit || '-'}`
                : option.name"
              :value="option.id"
            />
          </el-select>
        </div>

        <div v-if="rawInputDialog.inputSource === 'RAW_MATERIAL'" class="raw-input-field">
          <label class="raw-input-label">
            它和「{{ rawInputDialog.mainMaterialName }}」是什么关系
          </label>
          <div class="raw-input-relations">
            <label
              v-for="option in RAW_INPUT_RELATIONS"
              :key="option.value"
              class="raw-input-relation"
              :class="{ 'is-active': rawInputDialog.relation === option.value }"
            >
              <input
                v-model="rawInputDialog.relation"
                type="radio"
                name="raw-input-relation"
                :value="option.value"
                :data-testid="`raw-input-relation-${option.value}`"
              />
              <span class="raw-input-relation-title">{{ option.title }}</span>
              <span class="raw-input-relation-hint">{{ option.hint }}</span>
            </label>
          </div>
        </div>

        <div class="raw-input-actions">
          <button
            type="button"
            class="el-button"
            data-testid="raw-input-cancel"
            @click="closeRawInputDialog"
          >取消</button>
          <button
            type="button"
            class="el-button el-button--primary"
            :disabled="!rawInputDialogReady"
            data-testid="raw-input-confirm"
            @click="confirmAddRawInput"
          >确定</button>
        </div>
      </div>
    </div>

    <!-- 版本记录只展示当前生效配置及真实绑定过生产计划的历史配置。 -->
    <el-drawer v-model="versionDrawerVisible" title="生产版本记录" direction="rtl" size="520px">
      <div v-loading="versionLoading" class="version-list">
        <el-empty v-if="!versionList.length && !versionLoading" description="暂无版本记录" :image-size="80" />
        <div v-for="v in versionList" :key="v.definitionVersion" class="version-row" data-testid="version-row">
          <div class="version-meta">
            <span class="version-num">v{{ v.definitionVersion }}</span>
            <el-tag size="small" :type="v.status === 'PUBLISHED' ? 'success' : v.status === 'SNAPSHOT' ? 'warning' : 'info'">
              {{ v.active ? '当前生效' : '生产历史' }}
            </el-tag>
            <el-tag v-if="v.active" size="small" type="warning">已启用</el-tag>
            <span class="version-time">{{ (v.updatedAt || '').replace('T', ' ').slice(0, 16) }}</span>
          </div>
          <div v-if="v.productionPlans.length" class="version-plan-list">
            <div class="version-plan-heading">绑定生产计划（{{ v.productionPlans.length }}）</div>
            <div v-for="plan in v.productionPlans" :key="plan.planId" class="version-plan-row">
              <span class="version-plan-number">{{ plan.planNumber || plan.planId }}</span>
              <span class="version-plan-status">{{ workflowPlanStatusLabel(plan.status) }}</span>
              <el-tag size="small" :type="plan.productionStarted ? 'warning' : 'info'">
                {{ plan.productionStarted ? '已开始报工 · 固定此版本' : '未报工' }}
              </el-tag>
            </div>
          </div>
          <el-button size="small" @click="previewVersion(v)">查看</el-button>
        </div>
      </div>
    </el-drawer>
  </div>
</template>

<script lang="ts">
import { createI18n } from 'vue-i18n';
import { pseudoLocale, pseudoMessage } from '@/i18n/pseudoLocale';

const draftActionZh = '生效该草稿';
const bomDraftI18n = createI18n({
  legacy: false,
  fallbackLocale: 'zh',
  messages: {
    zh: { activateDraft: draftActionZh },
    en: { activateDraft: 'Activate this draft' },
    it: { activateDraft: 'Attiva questa bozza' },
    ...(import.meta.env.DEV ? { [pseudoLocale]: { activateDraft: pseudoMessage(draftActionZh) } } : {}),
  },
});
</script>

<script setup lang="ts">

import { computed, h, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue';
import gsap from 'gsap';
import { prefersReducedMotion } from '@/utils/motion/prefersReducedMotion';
import {
  MarkerType,
  SelectionMode,
  VueFlow,
  useVueFlow,
  Handle,
  Position,
  type Connection,
  type Edge,
  type EdgeMouseEvent,
  type Node,
  type NodeMouseEvent,
  type ViewportTransform,
} from '@vue-flow/core';
import { Background } from '@vue-flow/background';
import { Controls } from '@vue-flow/controls';
import { ElMessage, ElMessageBox } from 'element-plus';
import { useRouter } from 'vue-router';
import { get, patch, post, put } from '@/api/request';
import { i18n } from '@/i18n';
import { useT } from '@/i18n-pilot/useT';
import { effectiveLocale } from '@/i18n/preferences';
import { localeChain } from '@/i18n/localeRegistry';
import { getUnitCatalog, type UnitCatalogItem } from '@/api/unitContract';
import {
  createWorkProcess,
  getActiveWorkProcesses,
  getWorkProcessCategories,
  getProductWorkProcesses,
  updateWorkProcess,
  type WorkProcessItem,
  type WorkProcessOutputMaterialKind,
} from '@/api/processProduction';
import UnitSelect from '@/components/common/UnitSelect.vue';
import WorkProcessAIChatPanel from '@/views/system/components/WorkProcessAIChatPanel.vue';
import {
  previewWorkflowAiDefinitions,
  resolveWorkflowAiAllocation,
  workflowAiStableJson,
  type WorkflowAiPreview,
} from './workflowAiPreview';
import { fillOmittedSpecFields, preserveExistingWorkflowValues } from './workflowAiPreserve';
import WorkflowMaterialNode from './WorkflowMaterialNode.vue';
import WorkflowProcessNode from './WorkflowProcessNode.vue';
import WorkflowCompletenessBadge from './WorkflowCompletenessBadge.vue';
import WorkflowCompletenessList from './WorkflowCompletenessList.vue';
import WorkflowAuxiliaryNode from './WorkflowAuxiliaryNode.vue';
import WorkflowPackagingNode from './WorkflowPackagingNode.vue';
import WorkflowFusedStrip from './WorkflowFusedStrip.vue';
import { CREATE_SKU_SENTINEL } from './WorkflowSkuPicker.vue';
import WorkflowSpecialOutputChooser from './WorkflowSpecialOutputChooser.vue';
import WorkflowReworkConfigDrawer from './WorkflowReworkConfigDrawer.vue';
import WorkflowTimeLimitConfigDrawer from './WorkflowTimeLimitConfigDrawer.vue';
import type { TimeLimitPortRow } from './workflowTimeLimit';
import type { WorkflowPortTimeLimit } from '@/api/processTimeLimit';
import { buildCcpPointsFromSpec, buildProcessParamsFromSpec, listPendingItems, processParamsOf } from './workflowPendingConfirmations';
import {
  FUSED_MATERIAL_OWNER_WIDTH,
  FUSED_PROCESS_OWNER_WIDTH,
  fusedBelowOffset,
  fusedGroupBounds,
  fusedGroupNodeIds,
  reconcileFocusIds,
  type FusedAttachmentDescriptor,
  type FusedSizeLike,
} from './workflowFusedGroups';
import {
  deriveReworkTargetContext,
  planReworkTargetWrites,
  pruneReworkPolicies,
  selectedTargetProcessIds,
  sourceProcessOfRework,
  type ReworkTargetContext,
  assignReworkPairs,
  reworkPairsForProcess,
  type ReworkPair,
  downstreamFinishedSkuIds,
} from './workflowReworkTargets';
import { specialOutputOption, type SpecialOutputKind } from './workflowSpecialOutputs';
import {
  buildRawMaterialSegmentTree,
  isRawMaterialOption,
  resolveRawMaterialByExactName,
  type MaterialSegmentNode,
  type RawMaterialPickerOption,
} from './rawMaterialCatalog';
import { classifyOutputSkuCategory, matchOutputSkuByName } from './outputSkuClassification';
import { needsPrimaryOutputKindUpdate } from './processOutputKindCompatibility';
import { usePinyinFilter } from './pinyinInitials';
import { classifyCanvasTopology, terminalOutputLabels } from './workflowClassification';
import {
  BOM_OVERLAY_PREFIX,
  deriveBomOverlay,
  isDerivedBomOverlayConnection,
  isBomOverlayEdge,
  selectObsoleteBomInputs,
  isBomOverlayNode,
  stripBomOverlay,
  stripBomOverlayEdges,
  type BomOverlayAuxiliaryInput,
  type BomOverlayPackagingInput,
  type BomOverlaySourceNode,
  type BomOverlaySourceNodeData,
} from './bomOverlay';
import {
  buildDraftBomNotice,
  isWritableRecipe,
  pickEditableRecipe,
  pickOwningProductId,
} from './bomEditableRecipe';
import type { DraftBomNotice } from './bomEditableRecipe';
import type { WorkflowBomSyncIssue, WorkflowCompletenessGroup, WorkflowCompletenessIssue, WorkflowMaterialBinding, WorkflowPackagingBinding } from './types';
import {
  allowsInjection,
  allowsPotRatio,
  isValidDosagePerKgG,
  isValidInjectionAmount,
  isValidSubsequentPotRatio,
} from './seasoningProcessCategory';
import { createBomDraftEnsurer } from './bom/bomDraftLifecycle';
import { missingPriceBindingIds } from './bom/seasoningModel';
import { markersForAuxiliaryRow, markersForPackagingRow } from './bomOverlayMarkers';
import type {
  AuxiliaryCellData, AuxiliaryCellRow, PackagingCellData, PackagingCellRow,
} from './bomOverlayTypes';
import type { ByproductMaterialOption } from './WorkflowMaterialNode.vue';
import type { BomRowMarker } from './bomOverlayMarkers';
import {
  formatAuxiliaryDosageText,
  formatPackagingDosageText,
  formatPackagingNaturalHint,
} from './bomOverlayRowFormat';
import {
  bomRecipeApi,
  bomSeasoningApi,
  exportWorkflowBom,
  type BomItemSubstituteView,
  type BomRecipeItemView,
  type BomRecipeSummary,
  type SeasoningBindingView,
  type SeasoningProcessView,
  type SeasoningWorkspace,
} from '@/api/bom';
import { bigCategoryOf } from '@/utils/materialCategory';
import { toDateString } from '@/utils/dateFormat';
import { PROCESS_SECRET_LABEL, isProcessSecretRow, processSecretMessage } from '@/utils/processSecretField';
import {
  selectAuxiliaryMaterials,
  selectByproductMaterials,
  selectPackagingMaterials,
  type BomOverlayMaterialRow,
} from './bomOverlayMaterialSources';
import SeasoningBindingDialog, { type SeasoningMaterialOption } from './bom/SeasoningBindingDialog.vue';
import PackagingBindingDialog, { type PackagingMaterialOption, type PackagingRowPayload } from './PackagingBindingDialog.vue';
import {
  activateProductProcessWorkflow,
  deactivateProductProcessWorkflow,
  getWorkflowBomSyncPreflight,
  getProductProcessWorkflow,
  getProductProcessWorkflowActivation,
  getProductProcessWorkflowVersion,
  getRecipePinnedToWorkflow,
  listProductProcessWorkflowVersions,
  publishAndActivateProductProcessWorkflow,
  getProductConfigurationReadiness,
  saveProductProcessWorkflowDraft,
  checkProductProcessWorkflowCompleteness,
  type WorkflowVersionSummary,
} from './workflowApi';
import {
  resolveWorkflowPublishCommand,
  type WorkflowPublishCommand,
} from './workflowPublishCommand';
import {
  canPublishWorkflowWithBomSync,
  executeWorkflowPublishMutation,
  workflowBomSyncBlockingIssues,
  seasoningAbsenceWarning,
  workflowBomSyncStatusTitle,
} from './workflowPublishGate';
import {
  applyWorkflowPatches,
  autoLayoutWorkflow,
  createProcessBranch,
  createWorkflowFromLegacy,
  evaluateWorkflowConnection,
  snapPosition,
  toPlainWorkflowValue,
  validateWorkflow,
} from './workflowModel';
import {
  reconcileProcessPortQuantities,
  reconcileWorkflowUnits,
  visibleWorkflowLabel,
  workflowReportingUnit,
  type WorkflowUnitContext,
  type WorkflowUnitIssue,
} from './workflowUnits';
import type {
  MaterialNodeData,
  ProductProcessWorkflowActivation,
  ProcessNodeData,
  ProcessPort,
  ProductProcessNodeKind,
  ProductProcessWorkflowDefinition,
  ProductProcessWorkflowEdge,
  ProductProcessWorkflowNode,
  WorkflowBomSyncPreflight,
  WorkflowValidationError,
} from './types';

import '@vue-flow/core/dist/style.css';
import '@vue-flow/core/dist/theme-default.css';
import '@vue-flow/controls/dist/style.css';

interface SkuOption {
  id: string;
  name: string;
  code?: string;
  unit?: string;
  specification?: string;
  productCategory?: string;
  isActive?: boolean;
  gramsPerUnit?: number | null;
  detailLoaded?: boolean;
}

/** Current ACTIVE recipe item shape used by the workflow material picker. */
interface BomRecipeItemOption {
  materialTypeId: string;
  materialName?: string;
  unit?: string;
  materialCategory?: string;
}

interface BomRecipeDetailOption {
  items?: BomRecipeItemOption[];
  version?: number | null;
  status?: string | null;
  workflowId?: number | null;
  workflowDefinitionVersion?: number | null;
  workflowRevisionId?: number | null;
  workflowRevisionHash?: string | null;
}

interface BomProductTarget {
  id: string;
  name: string;
}

interface ActiveBomRevision {
  version?: number | null;
  workflowId?: number | null;
  workflowDefinitionVersion?: number | null;
  workflowRevisionId?: number | null;
  workflowRevisionHash?: string | null;
}

interface WorkflowIdentity {
  factoryId: string;
  productTypeId: string;
}

interface SkuBindingTarget {
  processId: string;
  portId: string;
}

const { t: workflowText } = useT();

const props = defineProps<{
  canUseCanvasAi?: boolean;
  factoryId: string;
  productTypeId: string;
  productName: string;
  canWrite: boolean;
  // 仅用于读取旧 owner-centric 数据时的初始锚点兼容，不得限制可编辑的画布拓扑。
  rawOwnerMode?: boolean;
}>();

const router = useRouter();
const {
  fitView, getViewport, setViewport, findNode, getSelectedNodes, removeSelectedNodes,
  nodes: graphNodes,
} = useVueFlow('product-process-workflow');
const definition = ref<ProductProcessWorkflowDefinition | null>(null);
const activation = ref<ProductProcessWorkflowActivation | null>(null);
const loadedDefinitionIdentity = ref<WorkflowIdentity | null>(null);
const flowNodes = ref<Node[]>([]);
const flowEdges = ref<Edge[]>([]);
// The preview and apply buttons must consume the same compiled after-canvas;
// re-running the compiler would generate fresh node ids and could diverge from
// the rows the user reviewed. Entries are replaced when the canvas revision is
// rechecked by the chat panel.
const preparedAiDefinitions = new Map<string, ProductProcessWorkflowDefinition>();
const preparedAiWarnings = new Map<string, string[]>();
const loading = ref(false);
const catalogLoading = ref(false);
const loadedCatalogFactoryId = ref<string | null>(null);
const loadedCatalogCanWrite = ref(false);
const saving = ref(false);
const publishing = ref(false);
const workflowBomSyncPreflight = ref<WorkflowBomSyncPreflight | null>(null);
// Rejection details from the shared AI compiler are part of the review surface;
// dry-run must not drop them merely because it has no persistence side effect.
const workflowAiRejectionWarnings = ref<string[]>([]);
function bomIssueText(issue: WorkflowBomSyncIssue): string {
  const name = visibleWorkflowLabel(issue.materialName);
  return name && name !== issue.materialTypeId && !issue.message.includes(name)
    ? `${name}：${issue.message}` : issue.message;
}

const workflowBomSyncIssues = computed(() => (
  workflowBomSyncBlockingIssues(workflowBomSyncPreflight.value, workflowText)
));
const workflowBomSyncBlocked = computed(() => workflowBomSyncIssues.value.length > 0);
const repairingSeasoning = ref(false);
const openingSubstituteCycle = ref(false);

async function openSubstituteCycleEditor(issue: WorkflowBomSyncIssue): Promise<void> {
  const identity = currentLoadedIdentity();
  const revisionId = definition.value?.revisionId;
  const revisionHash = definition.value?.revisionHash;
  const productTypeId = issue.repairProductTypeId;
  const accessGeneration = writeAccessGeneration;
  if (!identity || !revisionId || !revisionHash || !productTypeId || !issue.processNodeId || !issue.materialTypeId
      || openingSubstituteCycle.value || repairingSeasoning.value || publishing.value) return;

  const stillCurrent = () => isCurrentBomWriteAccess(identity, accessGeneration) && !dirty.value
    && definition.value?.revisionId === revisionId && definition.value.revisionHash === revisionHash
    && workflowBomSyncPreflight.value?.targetWorkflowRevisionId === revisionId;
  if (!stillCurrent()) return;
  const openFailed = () => workflowText('production.workflow_apply.substitute_cycle_open_failed');

  openingSubstituteCycle.value = true;
  try {
    await ensureBomOverlayMaterials();
    if (!stillCurrent() || !bomOverlayMaterialsLoaded.value) return;

    const prepared = await bomRecipeApi.ensureDraft(identity.factoryId, productTypeId, revisionId, undefined, revisionHash);
    if (!stillCurrent()) return;
    const draft = prepared.data;
    if (!prepared.success || !draft || draft.productTypeId !== productTypeId || draft.factoryId !== identity.factoryId) {
      throw new Error(prepared.message || openFailed());
    }
    const [response, relationResponse] = await Promise.all([
      bomSeasoningApi.getWorkspace(identity.factoryId, draft.id),
      bomRecipeApi.listSubstitutes(identity.factoryId, draft.id),
    ]);
    if (!stillCurrent()) return;

    const workspace = response.data;
    const process = workspace?.processes.find((row) => row.workflowProcessNodeId === issue.processNodeId);
    const bindings = process?.bindings.filter((row) => row.materialTypeId === issue.materialTypeId);
    const binding = bindings?.[0];
    if (!response.success || !workspace?.editable || workspace.recipeId !== draft.id
        || workspace.productTypeId !== productTypeId || workspace.workflowRevisionId !== revisionId
        || workspace.workflowRevisionHash !== revisionHash || !process || bindings?.length !== 1 || !binding
        || !relationResponse.success || !relationResponse.data) {
      throw new Error(openFailed());
    }
    const relations = seasoningSubstituteRelations(relationResponse.data, binding);
    if (relations.length === 0) throw new Error(openFailed());
    showAuxiliaryEditor(identity.factoryId, draft.id, workspace.seasoningRevision, process, binding, relations);
  } catch (error) {
    if (stillCurrent()) ElMessage.error(error instanceof Error ? error.message : openFailed());
  } finally {
    openingSubstituteCycle.value = false;
  }
}

async function repairInvalidSeasoning(issue: WorkflowBomSyncIssue): Promise<void> {
  const identity = currentLoadedIdentity();
  const revisionId = definition.value?.revisionId;
  const revisionHash = definition.value?.revisionHash;
  const targetProduct = issue.repairProductTypeId;
  const action = issue.repairActionLabel;
  if (!identity || !revisionId || !revisionHash || !targetProduct || !action || !canEdit.value || dirty.value
      || workflowBomSyncPreflight.value?.targetWorkflowRevisionId !== revisionId
      || openingSubstituteCycle.value || repairingSeasoning.value || publishing.value) return;

  const stillCurrent = () => propsMatchIdentity(identity)
    && definition.value?.revisionId === revisionId && definition.value?.revisionHash === revisionHash
    && canEdit.value && !dirty.value;
  repairingSeasoning.value = true;
  try {
    await ElMessageBox.confirm([issue.message, issue.action].filter(Boolean).join('\n'), action, {
      type: 'warning',
      confirmButtonText: action,
    });
    if (!stillCurrent()) return;
    const prepared = await bomRecipeApi.ensureDraft(identity.factoryId, targetProduct, revisionId, undefined, revisionHash);
    const draft = prepared.data;
    if (!prepared.success || !draft) {
      throw new Error(prepared.message || i18n.global.t('production.workflow_seasoning_repair.draft_failed'));
    }
    const response = await bomSeasoningApi.getWorkspace(identity.factoryId, draft.id);
    if (!stillCurrent()) return;
    const workspace = response.data;
    const invalid = workspace?.anomalies.filter((row) => row.code === 'INVALID_PROCESS'
      && row.recipeId === draft.id && row.workflowProcessNodeId === issue.processNodeId
      && (row.materialTypeId ?? null) === issue.materialTypeId
      && (issue.materialTypeId != null || row.materialName === issue.materialName));
    const bindingId = invalid?.[0]?.bindingId;
    if (!response.success || !workspace?.editable || workspace.workflowRevisionId !== revisionId
        || invalid?.length !== 1 || bindingId == null) {
      throw new Error(i18n.global.t('production.workflow_seasoning_repair.binding_not_found'));
    }
    const deleted = await bomSeasoningApi.deleteBinding(
      identity.factoryId, draft.id, bindingId, workspace.seasoningRevision, revisionId, revisionHash,
    );
    if (!deleted.success) {
      throw new Error(deleted.message || i18n.global.t('production.workflow_seasoning_repair.delete_failed'));
    }
    const preflight = await getWorkflowBomSyncPreflight(identity.factoryId, identity.productTypeId);
    if (!stillCurrent()) return;
    if (!preflight.success || !preflight.data) {
      throw new Error(preflight.message || i18n.global.t('production.workflow_seasoning_repair.refresh_failed'));
    }
    workflowBomSyncPreflight.value = preflight.data;
    await loadBomOverlayData({ preferredDraft: draft });
  } catch (error) {
    if (error === 'cancel' || error === 'close' || !stillCurrent()) return;
    ElMessage({
      type: 'error',
      message: error instanceof Error ? error.message : i18n.global.t('production.workflow_seasoning_repair.delete_failed'),
      duration: 0,
      showClose: true,
    });
  } finally {
    repairingSeasoning.value = false;
  }
}
// 发布确认框显示期间也要锁住动作，避免连续点击叠加多个确认框/发布请求。
const publishConfirming = ref(false);
const activationChanging = ref(false);
const dirty = ref(false);
const selectedNodeId = ref('');
const interactionMode = ref<'PAN' | 'SELECT'>('PAN');
function isCanvasElementSelected(element: Node | Edge): boolean {
  return Boolean((element as { selected?: boolean }).selected);
}

const selectedCellIds = computed(() => flowNodes.value.filter(isCanvasElementSelected).map((node) => node.id));
const selectedCellCount = computed(() => selectedCellIds.value.length);
const selectedEdgeIds = computed(() => flowEdges.value.filter(isCanvasElementSelected).map((edge) => edge.id));
const selectedEdgeCount = computed(() => selectedEdgeIds.value.length);
const selectedSelectionCount = computed(() => selectedCellCount.value + selectedEdgeCount.value);
// #8 拖拽连线态: connectingFromKind 驱动画布上非法目标 cell 灰化; selectedEdgeId 支持连错删边
const connectingFromKind = ref<'' | 'MATERIAL' | 'PROCESS'>('');
const selectedEdgeId = ref('');
const canvasRef = ref<HTMLElement | null>(null);
let gsapCtx: gsap.Context | null = null;
/** 画布上是一张还没存过的起步图 (服务端没有这个产品的 Workflow)。可手动保存, 但不自动保存。 */
const unsavedNewDefinition = computed(() => Boolean(definition.value) && !definition.value?.id);
let autoSaveTimer: ReturnType<typeof setTimeout> | null = null;
let autoSaveGeneration = 0;
let autoSaveBarrierDepth = 0;
// #11 fix: 每次本地改动 +1; 保存时对比, 若 PUT 往返期间有新改动则不 hydrate 覆盖 (防丢在途编辑)
let editSeq = 0;
// #12b: 版本记录浏览 (只读查看之前发布过的版本); previewingVersion 非空时 = 正在预览历史版本
const versionDrawerVisible = ref(false);
const versionList = ref<WorkflowVersionSummary[]>([]);
const versionLoading = ref(false);
const history = ref<ProductProcessWorkflowDefinition[]>([]);
const dragStartSnapshot = ref<ProductProcessWorkflowDefinition | null>(null);
/**
 * 拖【浮层】Cell 时真实 Cell 的原位置 —— 用于把被顺带拖走的真实 Cell 还原。
 * 见 onNodeDragStart 的浮层分支; 普通 ref 即可(纯过程状态, 不需要响应式)。
 */
let overlayDragOrigins: Map<string, { x: number; y: number }> | null = null;
const workProcessOptions = ref<WorkProcessItem[]>([]);
const workProcessCategories = ref<string[]>([]);
const skuOptions = ref<SkuOption[]>([]);
const rawMaterialOptions = ref<RawMaterialPickerOption[]>([]);
/**
 * 物料档案的 id → 主单位，**未按业务分类过滤**。只服务单位上下文。
 * ⛔ 不要拿它去填任何选择器 —— 那些选择器各有各的业务过滤（原料只选原料、
 *    副产只选打了副产标记的），混用会把不该出现的选项放进去。
 */
const materialArchiveForUnits = ref<Array<{ id: string; unit: string }>>([]);
const rawMaterialSegments = ref<MaterialSegmentNode[]>([]);
/**
 * 新增原料 Cell 的关系弹窗 (2026-08-10)。
 *
 * 两个选项对下游的算法完全不同, 所以必须问清:
 * - 替代料 · 投其一 → 顶替主料, 两者只投一个。合成一个逻辑投入, 不重复计入需求与成本。
 * - 另一种投入 · 都要投 → 各自是独立需求。逻辑投入 +1。
 *
 * ⛔ 不问换算系数 —— 生产用原料统一 kg (spec D8)。
 */
const RAW_INPUT_RELATIONS = [
  {
    value: 'SUBSTITUTE',
    title: '替代料 · 投其一',
    hint: '顶替主料，两者只投一个。合成一个逻辑投入，不重复计入需求与成本。',
  },
  {
    value: 'PARALLEL',
    title: '另一种投入 · 都要投',
    hint: '各自是独立需求。逻辑投入 +1。',
  },
] as const;
const rawInputDialog = reactive({
  visible: false,
  processId: '',
  processName: '',
  mainMaterialNodeId: '',
  mainMaterialName: '',
  skuId: '',
  inputSource: 'RAW_MATERIAL' as 'RAW_MATERIAL' | 'EXTERNAL',
  relation: '' as '' | 'SUBSTITUTE' | 'PARALLEL',
});
/** 两项都选齐才能确定 —— 关系选项没有默认值, 默认值等于替用户做了决定。 */
const rawInputDialogReady = computed(
  () => Boolean(rawInputDialog.skuId)
    && (rawInputDialog.inputSource === 'EXTERNAL'
      || Boolean(rawInputDialog.relation)
      || !rawInputDialog.mainMaterialNodeId),
);
const unitCatalog = ref<UnitCatalogItem[]>([]);
// #3: 该产品 BOM 原辅料清单 (per-product, 随 productTypeId 变化而重新加载,
// 与 loadCatalogs 的"全厂字典"缓存粒度不同, 单独一个 ref + 单独一个 loader)。
const productBomItems = ref<BomRecipeItemOption[]>([]);
/**
 * **真的没有生效 BOM** 的产品 —— 接口连 recipe 对象都没返回。
 *
 * ⚠️ 2026-08-11 修正: 这个 ref 原先的填充判据是 `items.length === 0`, 也就是
 * 「生效配方里没有辅料/包材明细行」, 但横幅文案写的是「暂未读取到生效 BOM」。
 * 两者不是一回事 —— 一个**有**生效 BOM、只是还没配料的产品会被告知"没有生效 BOM",
 * 用户按提示去建 BOM, 结果它本来就有。F006 拓扑成品D 实撞 (生效 v5, 明细 0 行)。
 * 现在按「接口有没有返回 recipe」判, 空配方走 {@link bomEmptyProducts}。
 */
const bomMissingProducts = ref<BomProductTarget[]>([]);
/** 有生效 BOM, 但里面一条辅料/包材都还没配的产品 —— 这不是错误, 是「还没配」。 */
const bomEmptyProducts = ref<BomProductTarget[]>([]);
const activeBomByProduct = ref<Record<string, ActiveBomRevision>>({});
const bomProductionMismatchProducts = computed<BomProductTarget[]>(() => {
  const activeWorkflowId = activation.value?.enabled
    ? activation.value.activeWorkflowId
    : null;
  const activeDefinitionVersion = activation.value?.enabled
    ? activation.value.activeDefinitionVersion
    : null;
  if (activeWorkflowId == null || activeDefinitionVersion == null) return [];

  const seen = new Set<string>();
  return flowNodes.value
    .filter((node) => node.data?.kind === 'FINISHED_GOOD' && node.data?.skuId)
    .map((node) => ({
      id: String(node.data.skuId),
      name: String(node.data.name || node.data.skuId),
    }))
    .filter((target) => {
      if (seen.has(target.id)) return false;
      seen.add(target.id);
      const activeBom = activeBomByProduct.value[target.id];
      if (!activeBom) return false;
      const workflowIdMismatch = activeBom.workflowId != null
        && activeBom.workflowId !== activeWorkflowId;
      const definitionVersionMismatch = activeBom.workflowDefinitionVersion != null
        && activeBom.workflowDefinitionVersion !== activeDefinitionVersion;
      return workflowIdMismatch || definitionVersionMismatch;
    });
});
const bomRawMaterialIdList = computed(() => productBomItems.value.map((item) => item.materialTypeId));

// #Task6: BOM 浮层 cell(辅料/包材)数据 —— 与上面 productBomItems(扁平 id 清单,
// 只服务原料 picker)是并行的另一份数据, 保留分组(按工序/按产出)与展示字段,
// 专供 deriveBomOverlay 派生画布浮层节点, 详见 loadBomOverlayData()。
const bomOverlayAuxiliaryByProcess = ref<Record<string, BomOverlayAuxiliaryInput>>({});
const bomOverlayPackagingByOutput = ref<Record<string, BomOverlayPackagingInput>>({});
// 辅料编辑入口(直接复用 SeasoningBindingDialog)需要知道某个工序归哪个 recipe;
// 一个 workflow 可能有多个终端产出(=多个 recipe)共享同一批工序节点, 这里按
// "第一个覆盖该工序的 recipe 生效"简化 —— 联合生产场景下若不同 recipe 对同一
// 工序有不同辅料集合, 只展示/编辑第一个命中的, 已在 loadBomOverlayData 里注释。
const bomOverlayRecipeIdByProcess = ref<Record<string, string>>({});
// recipeId → 该版本能否直接写入(仅 DRAFT 可写)。生效版只能看, 落笔前必须先 ensureDraft。
const bomOverlayRecipeWritable = ref<Record<string, boolean>>({});
// 浮层缓存必须带完整产品身份；recipeId / processNodeId 在联合产品之间并不保证唯一。
const bomOverlayLoadedIdentity = ref<WorkflowIdentity | null>(null);
// recipeId → 归属产品 id, ensureDraft 需要按产品建草稿。
const bomOverlayProductIdByRecipe = ref<Record<string, string>>({});
/** 画布当前展示的是草稿的那些产品; 非空即代表「所见 ≠ 产线在跑的」。 */
const bomDraftNotices = ref<DraftBomNotice[]>([]);
const activatingBomDraft = ref(false);

/**
 * 顶部「版本状态」合并行 —— 每个产出产品一行, 取代原先纵向堆叠的三条 BOM 横幅
 * (草稿未生效 / 暂无生效 BOM / 生效 BOM 与已启用 Workflow 不一致)。
 *
 * ⚠️ 为什么合并: 那三条各自独立 `v-if`, 同一个产品可以同时命中两条, 画布上方被
 * 挤掉一大块; 更糟的是它们会互相矛盾 —— F006 实撞过「拓扑成品D 草稿 v7 尚未生效,
 * 生产仍使用生效版 v5」与「拓扑成品D 暂未读取到生效 BOM」同屏出现。
 *
 * ⚠️ 版本号必须带归属前缀: 这个页面同屏最多有四个 v 号 (工艺草稿 / 工艺已启用 /
 * BOM 草稿 / BOM 生效), 不标是谁的版本, 用户看到的就是一串对不上的数字。
 */
interface BomVersionLine {
  productId: string;
  productName: string;
  /** 该产品的 BOM 生效版本; null = 真的没有生效 BOM */
  activeVersion: number | null;
  /** 该产品的 BOM 草稿版本 (未生效); null = 没有待生效草稿 */
  draftVersion: number | null;
  /** 有生效 BOM, 但一条辅料/包材都没配 */
  activeIsEmpty: boolean;
  /** 生效 BOM 指向的 Workflow 与当前已启用的不是同一个 */
  mismatched: boolean;
  notice?: DraftBomNotice;
}

const bomVersionLines = computed<BomVersionLine[]>(() => {
  const byId = new Map<string, BomVersionLine>();
  const ensure = (id: string, name: string): BomVersionLine => {
    let line = byId.get(id);
    if (!line) {
      line = {
        productId: id,
        productName: visibleWorkflowLabel(name)
          || (id === props.productTypeId && visibleWorkflowLabel(props.productName))
          || workflowText('production.workflow_apply.unnamed_material'),
        activeVersion: activeBomByProduct.value[id]?.version ?? null,
        draftVersion: null,
        activeIsEmpty: false,
        mismatched: false,
      };
      byId.set(id, line);
    }
    return line;
  };
  // 🔴 逐产品取自己的 activeVersion —— 原横幅用 bomDraftNotices[0].activeVersion
  //    描述标题里列出的**所有**产品, 多产出画布上必然说错。
  bomDraftNotices.value.forEach((notice) => {
    const line = ensure(notice.productTypeId, notice.productName);
    line.draftVersion = notice.draftVersion ?? null;
    if (notice.activeVersion != null) line.activeVersion = notice.activeVersion;
    line.notice = notice;
  });
  bomMissingProducts.value.forEach((t) => { ensure(t.id, t.name).activeVersion = null; });
  bomEmptyProducts.value.forEach((t) => { ensure(t.id, t.name).activeIsEmpty = true; });
  bomProductionMismatchProducts.value.forEach((t) => { ensure(t.id, t.name).mismatched = true; });
  return [...byId.values()];
});

/**
 * 成品 Cell 上那颗气泡要显示的内容 —— 按 skuId 索引。
 *
 * Steve 2026-08-11: 「黄色横幅的内容, 能不能弄成小的气泡直接放到没有配置好的 cell 旁边」。
 * 顶部横幅的问题是**信息离它描述的对象太远**: 说「拓扑成品D 还没配辅料/包材」, 而用户要动手的
 * 地方在画布右下角那个 Cell 上, 中间隔着整张图。挂到 Cell 上就不用来回找。
 * 顶部只留跨对象的信息(工艺版本 / 归属搬迁), 那些本来就不属于任何单个 Cell。
 */
const bomStatusBySku = computed<Record<string, BomVersionLine>>(() => {
  const map: Record<string, BomVersionLine> = {};
  bomVersionLines.value.forEach((line) => { map[line.productId] = line; });
  return map;
});

/**
 * 成品 Cell 气泡文案 —— **只说产品级的事**。
 *
 * 🔴 2026-08-11 收窄 (Steve 指出): 原来这里还会说「还没配辅料 / 包材」, 有两个毛病:
 *
 * 1. **说错了地方** —— 辅料配在工序的辅料 Cell 上, 包材配在包材 Cell 上, 两个 Cell
 *    自己都已经在说 (辅料:「尚未建立配方」/ 包材:「0 种 · 未配」)。在成品 Cell 上再说
 *    一遍辅料, 用户会去成品 Cell 上找加辅料的入口 —— 那儿没有。
 * 2. **把两件事揉成一个判据** —— 判据是「配方明细行数 = 0」, 于是**配了辅料就等于
 *    连包材也不提了**。F006 拓扑成品C 实测: 1 行辅料、0 行包材, 气泡什么都不说,
 *    而包材确实没配。一个字段盖住了另一个字段的缺失。
 *
 * 现在成品 Cell 只留**没有别处能说**的两件: 还没建 BOM / 草稿未生效。
 */
function bomBubbleText(line: BomVersionLine): string {
  const unpriced = bomUnpricedCountByProduct.value[line.productId] ?? 0;
  const en = bomLanguage.value === 'en';
  const it = bomLanguage.value === 'it';
  const missingPrice = en ? `Unpriced auxiliary materials: ${unpriced}`
    : it ? `Materiali ausiliari senza prezzo: ${unpriced}` : `${unpriced} 项辅料缺价`;
  const suffix = unpriced > 0 ? ` · ${missingPrice}` : '';
  // 预览历史工艺版本时不显示今天的 BOM 状态 (D-S2-11): 那是现在的配方, 不是这个版本当时的。
  if (previewingVersion.value !== null) return '';
  if (line.draftVersion != null) return bomDraftStatus(line.draftVersion) + suffix;
  if (line.activeVersion == null) return workflowText('production.workflow_apply.bom_not_created');
  if (en) return `Active BOM v${line.activeVersion}${suffix}`;
  if (it) return `Distinta base attiva v${line.activeVersion}${suffix}`;
  return `BOM 生效 v${line.activeVersion}${suffix}`;
}

/**
 * 只有「需要用户动手」且**只能在成品 Cell 上动手**的才冒泡。
 * ⛔ 不含 activeIsEmpty —— 辅料/包材各自的 Cell 已经在说, 见 bomBubbleText 注释。
 */
function bomBubbleNeedsAction(line: BomVersionLine | undefined): boolean {
  return previewingVersion.value === null && !!line && (line.activeVersion == null || line.draftVersion != null);
}

const bomLanguage = computed(() => new Intl.Locale(localeChain(effectiveLocale.value)[0].intl).language);
function bomDraftStatus(version: number): string {
  if (bomLanguage.value === 'en') return `BOM draft v${version} is not active`;
  if (bomLanguage.value === 'it') return `Bozza v${version} della distinta base non attiva`;
  return `BOM 草稿 v${version} 未生效`;
}

const bomDraftAction = computed(() => bomDraftI18n.global.t('activateDraft', {}, {
  locale: effectiveLocale.value === pseudoLocale ? pseudoLocale : bomLanguage.value,
}));
const bomVersionHint = computed(() => {
  if (bomLanguage.value === 'en') {
    return 'The canvas shows auxiliary materials and packaging from the editable version. Edit quantities and batch order in the corresponding cells of the process steps below. On publication, the system reruns the authoritative checks and syncs automatically.';
  }
  if (bomLanguage.value === 'it') {
    return 'Il diagramma mostra i materiali ausiliari e gli imballaggi della versione modificabile. Modifica le quantità e la sequenza dei lotti nelle celle corrispondenti delle fasi qui sotto. Alla pubblicazione, il sistema ripete i controlli definitivi e sincronizza i dati automaticamente.';
  }
  return '画布上的辅料 / 包材显示的是可编辑版本的内容；用量与锅序直接在下方工序的 辅料 / 包材 cell 上改，发布时系统会重新执行权威检查并自动同步。';
});

/** 每行右侧的一句话状态, 按严重度取最该说的那一句 (不叠加, 一行只说一件事)。 */
function bomVersionLineText(line: BomVersionLine): string {
  if (line.activeVersion == null) {
    if (line.draftVersion != null) return bomDraftStatus(line.draftVersion);
    if (bomLanguage.value === 'en') {
      return 'No active BOM. Configure auxiliary materials or packaging in the cells below to automatically create the first draft.';
    }
    if (bomLanguage.value === 'it') {
      return 'Nessuna distinta base attiva. Configura i materiali ausiliari o gli imballaggi nelle celle qui sotto per creare automaticamente la prima bozza.';
    }
    return '还没有生效 BOM —— 在下方辅料 / 包材 cell 上配置即可自动建首版草稿';
  }
  if (bomLanguage.value === 'en') {
    const parts = [`Active BOM v${line.activeVersion}`];
    if (line.activeIsEmpty) parts.push(' (no auxiliary materials or packaging configured)');
    if (line.draftVersion != null) parts.push(` · ${bomDraftStatus(line.draftVersion)}`);
    if (line.mismatched) parts.push(' · Differs from the enabled workflow. Syncs automatically on publication.');
    return parts.join('');
  }
  if (bomLanguage.value === 'it') {
    const parts = [`Distinta base attiva v${line.activeVersion}`];
    if (line.activeIsEmpty) parts.push(' (nessun materiale ausiliario o imballaggio configurato)');
    if (line.draftVersion != null) parts.push(` · ${bomDraftStatus(line.draftVersion)}`);
    if (line.mismatched) parts.push(' · Differisce dal flusso di lavoro attivo. Sincronizzazione automatica alla pubblicazione.');
    return parts.join('');
  }
  const parts: string[] = [`BOM 生效 v${line.activeVersion}`];
  if (line.activeIsEmpty) parts.push('（还没配辅料 / 包材）');
  if (line.draftVersion != null) parts.push(`· ${bomDraftStatus(line.draftVersion)}`);
  if (line.mismatched) parts.push('· 与已启用工艺不一致，发布时自动同步');
  return parts.join('');
}

/**
 * 有没有「需要用户动手」的事 —— 没建 BOM, 或有草稿等着生效。
 * 纯陈述性的差异(生效 BOM 与已启用工艺不一致, 发布时会自动同步)不算, 它不需要用户做什么。
 */
const bomVersionNeedsAction = computed(() =>
  bomVersionLines.value.some((l) => l.activeVersion == null || l.draftVersion != null));
/**
 * 折叠态。⚠️ 不能写死 false —— 需要动手的事被折起来等于没提示。
 * 用户手动收起后不再自动弹开(bomVersionPanelTouched), 否则每次重算都跳回展开, 很烦。
 */
const bomVersionPanelOpen = ref(false);
const bomVersionPanelTouched = ref(false);
function toggleBomVersionPanel(): void {
  bomVersionPanelTouched.value = true;
  bomVersionPanelOpen.value = !bomVersionPanelOpen.value;
}

function bomActivationText(name: string, version: number | string) {
  if (bomLanguage.value === 'en') return {
    title: 'Activate BOM draft', confirm: 'Activate', cancel: 'Cancel',
    body: `Draft v${version} will become the only active BOM for ${name}. `
      + 'Plans with no production reports will use the new settings. Plans where reporting has started will keep their current settings. Activate this draft?',
    success: `BOM draft activated for ${name}`,
    failed: 'Activation failed. See the BOM page for details.',
    retry: 'Activation failed. Try again later.',
  };
  if (bomLanguage.value === 'it') return {
    title: 'Attiva la bozza della distinta base', confirm: 'Attiva', cancel: 'Annulla',
    body: `La bozza v${version} diventerà l’unica distinta base attiva per ${name}. `
      + 'I piani per cui non è iniziata la consuntivazione della produzione useranno le nuove impostazioni. Gli altri manterranno quelle attuali. Attivare la bozza?',
    success: `Bozza della distinta base attivata per ${name}`,
    failed: 'Attivazione non riuscita. Consulta la pagina della distinta base per i dettagli.',
    retry: 'Attivazione non riuscita. Riprova più tardi.',
  };
  return {
    title: '生效 BOM 草稿', confirm: '生效', cancel: '取消',
    body: `激活后 ${name} 草稿 v${version} 将成为唯一生效 BOM。`
      + '未开始正式报工的计划会同步采用新配置；已开始报工的计划保留原配置。确认生效？',
    success: `${name} 草稿已生效`,
    failed: '生效失败，请到 BOM 页查看具体原因',
    retry: '生效失败，请稍后重试',
  };
}

/**
 * 生效是影响生产的动作，与 BOM 页一样先确认再执行。
 * 不在这里自己判「能不能生效」—— 后端做权威校验, 前端复述一遍只会两处口径打架。
 */
async function activateBomDraft(notice: DraftBomNotice | undefined): Promise<void> {
  if (!notice || activatingBomDraft.value) return;
  const name = bomStatusBySku.value[notice.productTypeId]?.productName
    || workflowText('production.workflow_apply.unnamed_material');
  const copy = bomActivationText(name, notice.draftVersion ?? '-');
  try {
    await ElMessageBox.confirm(copy.body, copy.title, {
      confirmButtonText: copy.confirm, cancelButtonText: copy.cancel, type: 'warning',
    });
  } catch {
    return;
  }

  activatingBomDraft.value = true;
  try {
    const response = await bomRecipeApi.activate(props.factoryId, notice.recipeId);
    if (!response?.success) {
      ElMessage.error(visibleWorkflowLabel(response?.message) || copy.failed);
      return;
    }
    ElMessage.success(copy.success);
    await loadBomOverlayData();
    await loadProductBom({ force: true });
  } catch (error) {
    ElMessage.error((error instanceof Error && visibleWorkflowLabel(error.message)) || copy.retry);
  } finally {
    activatingBomDraft.value = false;
  }
}

/**
 * 生效版不可写, 但用户在画布上点「+ 加辅料」时不该被甩去别的页面自己克隆。
 * ensureDraft 会复用已有草稿(不是每次都克隆), 所以重复点击不会撑爆版本上限。
 * 拿到草稿后必须重载浮层 —— 否则弹窗拿到的行 id 仍属于旧版本。
 */
const ensureBomDraftRecipe = createBomDraftEnsurer(
  bomRecipeApi.ensureDraft,
  async (draft) => { await loadBomOverlayData({ preferredDraft: draft }); },
);

/**
 * 该工序的辅料记到哪个成品的 BOM 上。有 BOM 时靠 recipe 反查; 冷启动(零版本)时
 * 没有 recipe 可查, 从图上的终端产出反推 —— 见 pickOwningProductId 的取舍说明。
 */
function resolveProductForProcess(processNodeId: string): string | null {
  const viaRecipe = bomOverlayRecipeIdByProcess.value[processNodeId];
  if (viaRecipe) return bomOverlayProductIdByRecipe.value[viaRecipe] ?? null;
  return pickOwningProductId(
    flowNodes.value
      .filter((node) => node.data?.kind === 'FINISHED_GOOD')
      .map((node) => ({ skuId: node.data?.skuId == null ? null : String(node.data.skuId) })),
  );
}

/** 返回可写的 recipeId; 当前解析到的若非草稿, 先就地建/取草稿再重载浮层。 */
/**
 * 「旧工艺中的原料投入在目标工艺中已不存在」的**可执行出口**。
 *
 * 触发场景是正常业务动作: 同一个产品换原料/改配方(换供应商等)。旧 BOM 里那几行
 * 绑着旧画布的投入口(`workflowMaterialNodeId`), 新画布上找不到对应槽位, 升级就被拦。
 *
 * ⚠️ 判定用的是「绑定的画布节点还在不在**当前画布**上」, 而不是照抄错误消息里的物料名 ——
 * 同一个物料可能同时有一行是活的、一行是孤儿, 按名字删会误删活的那行。
 *
 * ⛔ 不做批量自动清理: 逐行列出来让用户确认。删 BOM 行会连带用量与成本, 不能替他决定。
 *
 * @return true = 用户确认并已移除(调用方可重试); false = 不是这个错 / 没找到孤儿 / 用户取消
 */
async function repairObsoleteBomInputs(productTypeId: string, error: unknown): Promise<boolean> {
  if (workflowErrorCode(error) !== 'BOM_WORKFLOW_UPGRADE_OBSOLETE_INPUT') return false;
  let items: BomRecipeItemView[] = [];
  try {
    const current = await bomRecipeApi.getCurrentByProduct(props.factoryId, productTypeId);
    items = current?.data?.items ?? [];
  } catch {
    return false;   // 读不到配方就别猜, 让原始报错照常显示
  }
  const realNodes = flowNodes.value.filter((n) => !isBomOverlayNode(n));
  const liveNodeIds = new Set(realNodes.map((n) => n.id));
  // 后端判过期看的是【槽位/投入口】有没有被认领, 不是节点在不在 —— 只按节点判的话,
  // `material:raw` 这种通用稳定 id 任何画布上都有, 出口对原料投入永远打不开(2026-08-13 实测)。
  const liveInputPortIds = new Set(
    realNodes.flatMap((n) => {
      const ports = (n.data as { ports?: Array<{ id?: string | null }> } | undefined)?.ports ?? [];
      return ports.map((p) => p?.id).filter((id): id is string => !!id);
    }),
  );
  const obsolete = selectObsoleteBomInputs(items, liveNodeIds, liveInputPortIds);
  if (obsolete.length === 0) return false;                          // 判据对不上就别动手

  const names = obsolete.map((item) => item.materialName || item.materialTypeId).join('、');
  try {
    await ElMessageBox.confirm(
      `这 ${obsolete.length} 行配方绑在旧工艺的投入口上，新画布里已经没有对应位置：\n\n${names}\n\n`
      + '移除它们之后就能继续。⚠️ 会一并删掉这几行的用量与成本，删除后需要在新画布上重新配。',
      '移除旧工艺遗留的配方行',
      { type: 'warning', confirmButtonText: `移除这 ${obsolete.length} 行并重试`, cancelButtonText: '先不动' },
    );
  } catch {
    return false;   // 用户选择不动
  }
  // 🔴 2026-08-13: 这里原来逐行 DELETE /bom-recipes/items/{id} —— **那条路结构上走不通**:
  //   · 闸在建草稿时触发, 此刻草稿还没建成, 这些行属于 ACTIVE 配方, 而 deleteItem 第一件事
  //     就是 status != DRAFT → 拒;
  //   · 就算是 DRAFT, hasCompleteWorkflowIdentity 也会拒 —— 而「绑着画布槽位」正是这些行
  //     被选中的判据, 挑选条件与拒绝条件完全相同。
  // 生产实测: 点「移除并重试」后那几行原封不动, 用户回到原地。
  // 改为把「人已确认」回传给 ensure-draft, 由后端在同一事务里删它自己算出的孤儿行。
  return true;
}

async function resolveWritableRecipeId(
  productTypeId: string,
  recipeId: string | undefined,
  reread: () => string | undefined,
): Promise<string | null> {
  const accessGeneration = writeAccessGeneration;
  const identity = currentLoadedIdentity();
  if (!identity || !isCurrentBomWriteAccess(identity, accessGeneration)) return null;
  // recipeId 为空 = 该产品一条 BOM 版本都没有(冷启动)。与「有版本但不是草稿」一样,
  // 都靠 ensureDraft 收敛成一个可写草稿 —— 不必让用户先跑去别的页面建首版。
  if (recipeId && bomOverlayRecipeWritable.value[recipeId]) return recipeId;
  try {
    // 必须钉到画布当前 revision。省略它时，后端会按默认 Workflow 建草稿；当前正在
    // 编辑另一版草稿时，返回 workspace 的 processNodeId 对不上画布，详情入口就会
    // 误报“草稿已创建但未刷新”。
    await ensureBomDraftRecipe(props.factoryId, productTypeId, definition.value?.revisionId);
    if (!isCurrentBomWriteAccess(identity, accessGeneration)) return null;
  } catch (error) {
    if (!isCurrentBomWriteAccess(identity, accessGeneration)) return null;
    // 🔴 2026-08-12 (Steve 真机): 换原料后点「加辅料」被 409 拦下:
    //   「旧工艺中的原料投入在目标工艺中已不存在：2015胸肉
    //     提示: 请确认是否删除这些原料规则后再重试」
    //
    // 闸拦得对(不能悄悄丢掉用户填过的用量/成本行), 但**用户被告知去删, 却没有地方能删**。
    // (本仓 request.ts 处理 MATERIAL_UOM_UNCONFIGURED 时已明确写过「不给 dead-end 跳转」。)
    //
    // ⚠️ 2026-08-13 订正: 上一版出口是「列给用户确认后**逐行 DELETE**
    // /bom-recipes/items/{id}」—— 生产实测点下去那几行原封不动, 因为那条路
    // **结构上不可能成功**: 409 是在建草稿时触发的, 此刻草稿还没建成, 那几行属于
    // ACTIVE 配方(deleteItem 第一件事就是 status != DRAFT → 拒); 就算是 DRAFT,
    // hasCompleteWorkflowIdentity 也拒 —— 而「绑着画布槽位」正是这些行被选中的判据,
    // 挑选条件与拒绝条件完全相同。
    //
    // 现在的出口: 只取得用户确认, 然后带 dropObsoleteInputs 重试 ensure-draft,
    // 由后端在同一事务里删它自己算出的孤儿行(判定权不外移)。
    if (await repairObsoleteBomInputs(productTypeId, error)) {
      if (!isCurrentBomWriteAccess(identity, accessGeneration)) return null;
      try {
        // 带上「人已确认」重试。删哪几行由后端重算, 前端不送 id 列表。
        await ensureBomDraftRecipe(
          props.factoryId, productTypeId, definition.value?.revisionId, true);
        if (!isCurrentBomWriteAccess(identity, accessGeneration)) return null;
        ElMessage.success('已移除旧工艺遗留的配方行');
      } catch (retryError) {
        ElMessage.error(retryError instanceof Error ? retryError.message : '移除后仍无法创建 BOM 草稿');
        return null;
      }
    } else {
      ElMessage.error(error instanceof Error ? error.message : '无法创建 BOM 草稿，请稍后重试');
      return null;
    }
  }
  if (!isCurrentBomWriteAccess(identity, accessGeneration)) return null;
  // 重载后浮层已指向草稿, 重新读一次映射, 不要沿用旧 id。
  const refreshed = reread();
  if (!refreshed || !bomOverlayRecipeWritable.value[refreshed]) {
    ElMessage.error('BOM 草稿已创建，但画布未刷新到草稿版本，请手动刷新后重试');
    return null;
  }
  return refreshed;
}
const bomOverlaySeasoningWorkspaceByRecipe = ref<Record<string, SeasoningWorkspace>>({});
/** 每个产品有几条辅料绑定缺成本价 (工作区 MISSING_PRICE 计数); 气泡文案用。 */
const bomUnpricedCountByProduct = ref<Record<string, number>>({});
const bomOverlaySubstitutesByRecipe = ref<Record<string, BomItemSubstituteView[]>>({});
/**
 * 副产 cell 的可选物料。空列表**不是**「加载中」—— 见 WorkflowMaterialNode 的空态文案:
 * 档案里一个物料都没勾「这是副产」时, 必须给出去处而不是一个空下拉(防呆规则 5)。
 */
const byproductMaterialOptions = ref<ByproductMaterialOption[]>([]);
const byproductMaterialsLoaded = ref(false);
const bomOverlayMaterials = ref<SeasoningMaterialOption[]>([]);
const bomOverlayMaterialsLoaded = ref(false);
// #Task1(2026-08-05 bom-canvas-phase3-2): 包材编辑弹窗需要知道某个终端产出归哪个 recipe
// (镜像上面 bomOverlayRecipeIdByProcess 给辅料弹窗用的做法), 以及该产出当前的完整
// PACKAGING 明细原始行(不是 bomOverlayPackagingByOutput 里那份只供展示用的 PackagingCellRow
// —— 那份没有 materialTypeId/standardQuantity/替代关系等编辑必需字段)。
const bomOverlayRecipeIdByOutput = ref<Record<string, string>>({});
const bomOverlayPackagingRawByOutput = ref<Record<string, BomRecipeItemView[]>>({});

/**
 * 🔴 2026-08-12 (Steve): 不用辅料的工序, 空辅料 Cell 一直挂在上面看着像没配完。
 *
 * ⚠️ 这是**视图偏好, 存本地**, 刻意不进工艺定义 —— 本文件顶部 bomOverlay 的设计约束写着
 * 「改辅料只动 BOM 草稿, 不产生新工艺版本」, 因为工艺节点一改就动 revisionHash,
 * 所有钉了旧修订的 BOM 都要重新对齐。为了一个显示开关付那个代价不值。
 *
 * 代价说清楚: 它表达的是「我不想看到它」, **不是**「这道工序确实不用辅料」——
 * 换个人/换台电脑仍会看到完整 Cell。要跨人保留得走 BOM 侧新字段 + 迁移。
 *
 * 键按 工厂+产品 隔离, 否则切产品会串味。
 */
const collapsedAuxProcessIds = ref<Set<string>>(new Set());

// ── 融合附属卡片 / 特殊产出 / 聚焦（§6–§11） ──────────────
/**
 * VueFlow 实测到的节点尺寸。**只用于 CSS 偏移与自动布局的包围盒**，
 * ⛔ 绝不用来改 node position —— 那正是上一版让展开/收起漂移视口的成因。
 */
const measuredNodeSizes = computed<Record<string, FusedSizeLike>>(() => {
  const sizes: Record<string, FusedSizeLike> = {};
  for (const node of graphNodes?.value ?? []) {
    const dimensions = (node as { dimensions?: { width?: number; height?: number } }).dimensions;
    if (dimensions && Number(dimensions.height) > 0) {
      sizes[node.id] = { width: Number(dimensions.width) || 0, height: Number(dimensions.height) };
    }
  }
  return sizes;
});

/** 沉浸态的记忆键。⛔ 与折叠态那个键分开: 两件事, 合起来会互相覆盖。 */
const IMMERSIVE_STORAGE_KEY = 'cretas.workflow.immersive';

/** 量不到附属高度时按这个下限留白 —— 宁可多留也不能压上去。 */
const FUSED_ATTACHMENT_FALLBACK_HEIGHT = 120;

/** 这个物料节点是不是「特殊产出」（副产 / 不良品 / 回料）—— 唯一判据，⛔ 不在别处再写一次。 */
function isSpecialOutputNode(node: { data?: unknown }): boolean {
  const data = (node.data ?? {}) as MaterialNodeData;
  return data.isByproduct === true || data.isDefective === true || data.isRework === true;
}

/** 特殊产出节点 → 产出它的那道工序（真实边的 source）。 */
function ownerProcessOfSpecialOutput(nodeId: string): string | null {
  const edge = flowEdges.value.find((candidate) => candidate.target === nodeId
    && !isBomOverlayEdge(candidate as { id: string; source?: string; target?: string }));
  if (!edge) return null;
  const source = flowNodes.value.find((candidate) => candidate.id === edge.source);
  return source && (source.data as { kind?: string })?.kind === 'PROCESS' ? source.id : null;
}

/**
 * 当前画布上所有融合附属卡片的归属描述。
 * 上方：辅料（挂工序）/ 包材（挂成品）。下方：特殊产出（挂产出它的工序）。
 */
const fusedAttachments = computed<FusedAttachmentDescriptor[]>(() => {
  const list: FusedAttachmentDescriptor[] = [];
  const belowCounter = new Map<string, number>();
  for (const node of flowNodes.value) {
    if (isBomOverlayNode(node)) {
      const auxOwner = node.id.startsWith('bom-overlay:aux:') ? node.id.slice('bom-overlay:aux:'.length) : null;
      const packOwner = node.id.startsWith('bom-overlay:pack:') ? node.id.slice('bom-overlay:pack:'.length) : null;
      const ownerId = auxOwner ?? packOwner;
      if (ownerId) list.push({ id: node.id, ownerId, side: 'above', stackIndex: 0 });
      continue;
    }
    if (!isSpecialOutputNode(node)) continue;
    const ownerId = ownerProcessOfSpecialOutput(node.id);
    if (!ownerId) continue;
    const stackIndex = belowCounter.get(ownerId) ?? 0;
    belowCounter.set(ownerId, stackIndex + 1);
    list.push({ id: node.id, ownerId, side: 'below', stackIndex });
  }
  return list;
});

const fusedAttachmentById = computed(() => new Map(fusedAttachments.value.map((item) => [item.id, item])));

function isFusedAttachmentNode(nodeId: string): boolean {
  return fusedAttachmentById.value.has(nodeId);
}

/**
 * 下方附属卡片的 CSS 偏移：owner 高度 + 排在它前面那几条的高度。
 * 量不到返回 null —— 卡片先不显形，⛔ 不用 0 顶上（0 会把它画在 owner 身上）。
 */
function fusedBelowOffsetFor(nodeId: string): number | null {
  const attachment = fusedAttachmentById.value.get(nodeId);
  if (!attachment || attachment.side !== 'below') return null;
  const preceding = fusedAttachments.value
    .filter((item) => item.ownerId === attachment.ownerId
      && item.side === 'below'
      && item.stackIndex < attachment.stackIndex)
    .map((item) => item.id);
  return fusedBelowOffset(attachment.ownerId, preceding, measuredNodeSizes.value);
}

/**
 * 把每个融合附属卡片的位置**钉死等于它 owner 的位置**，并关掉独立拖动。
 *
 * 这两件事合起来才叫「融合」：位置相同 ⇒ 拖 owner 时整组一起走；
 * `draggable: false` ⇒ 用户扯不开它。
 */
function reconcileFusedPositions(): boolean {
  let changed = false;
  const ownerPosition = new Map(flowNodes.value.map((node) => [node.id, node.position]));
  for (const attachment of fusedAttachments.value) {
    const node = flowNodes.value.find((candidate) => candidate.id === attachment.id);
    const owner = ownerPosition.get(attachment.ownerId);
    if (!node || !owner) continue;
    if (node.position.x !== owner.x || node.position.y !== owner.y) {
      node.position = { x: owner.x, y: owner.y };
      changed = true;
    }
    if (node.draggable !== false) { node.draggable = false; changed = true; }
  }
  // 🔴 2026-09-01 owner 实测:「这边显示它的链路没有通」。
  //
  // 真因是我做融合时的一个物理事实没算到: 附属的位移走 CSS transform, 而
  // **transform 不改变布局盒**。附属的 node.position 等于 owner 的 position,
  // 于是 VueFlow 把连到它的边画到 owner 自己身上 —— 实测 material:byp 的布局盒在
  // y=-89(与 owner 重合), 视觉位置在 y=528, 边画在 y≈8..322, 三个位置互不相干。
  //
  // ⛔ 修法不是「把边挪过去」: 已确认原型里附属条**根本不画线**
  //   (`.node.attached-strip .port { display:none }`) —— 它是无缝贴在 owner 上的
  //   附属条, 不是画布上另一个需要连线才说得清关系的节点。
  // ⇒ 隐掉这条边。隐掉之后「贴着」本身就是那个关系的表达。
  const attachmentIds = new Set(fusedAttachments.value.map((item) => item.id));
  for (const edge of flowEdges.value) {
    const shouldHide = attachmentIds.has(edge.target) || attachmentIds.has(edge.source);
    if (shouldHide && edge.hidden !== true) { edge.hidden = true; changed = true; }
    // 取消融合(例如撤销掉副产标记)后要能恢复 —— ⛔ 不要只单向隐藏。
    if (!shouldHide && edge.hidden === true && !isBomOverlayEdge(edge)) {
      edge.hidden = false; changed = true;
    }
  }
  return changed;
}

/** 自动布局用：一个 owner 上下各被融合附属占掉多少高度。 */
function fusedExtentFor(nodeId: string): { above: number; below: number } {
  const mine = fusedAttachments.value.filter((item) => item.ownerId === nodeId);
  if (mine.length === 0) return { above: 0, below: 0 };
  return fusedGroupBounds(mine, measuredNodeSizes.value, FUSED_ATTACHMENT_FALLBACK_HEIGHT);
}

/**
 * ⛔ 展开/收起、打开抽屉这类**只改内部呈现**的动作，一律包在这里。
 *
 * 结构上它们本来就不动 node position（几何全在 CSS），所以这层是**第二道**保险：
 * 万一 VueFlow 因为重新测量产生漂移，用同一个 x/y/zoom 原样放回去，duration 0 不闪。
 * ⛔ 这里绝不调用 fitView / handleAutoLayout —— 只有用户明确点「自动布局」「适应画布」才允许 fit。
 */
async function withPreservedViewport<T>(action: () => T | Promise<T>): Promise<T> {
  const saved = typeof getViewport === 'function' ? getViewport() : null;
  const result = await action();
  await nextTick();
  if (saved && typeof setViewport === 'function') {
    await setViewport({ x: saved.x, y: saved.y, zoom: saved.zoom }, { duration: 0 });
  }
  return result;
}

// ── 聚焦与淡化（§9） ──────────────────────
/** 悬停产生的临时聚焦；移出即恢复。 */
const focusHoverIds = ref<Set<string> | null>(null);
/** 点击「定位」锁定的聚焦；再次点击取消。 */
const focusLockedIds = ref<Set<string> | null>(null);
const focusLockedTargetId = ref<string | null>(null);
/**
 * 配对高亮的**锚点**与**远端**。
 *
 * 已确认原型把这一对分成两种角色, 视觉完全不同:
 *   `pair-active`        —— 你正在看的这一端, 只给同色描边环;
 *   `pair-target-active` —— **远端**, 额外给一个浮标签「远程关联目标」+ 右上角脉冲圆点。
 * 差别的意义: 远端往往在画布另一头、屏幕外, 光有描边环你根本注意不到它亮了。
 * ⛔ 两端一视同仁 = 回到「整张图变灰」, 那正是 owner 说观感不对的地方。
 */
/**
 * 沉浸(全屏)态 —— 进页面**默认开**(owner 2026-09-01 指定)。
 *
 * 记住用户的选择: 有人会想看着左侧菜单干活, 每次进来又被强制全屏是骚扰。
 * ⛔ 读不到 localStorage 时默认 **true** 而不是 false —— 「读不到」不等于「用户关过」。
 */
const immersive = ref<boolean>((() => {
  try { return window.localStorage.getItem(IMMERSIVE_STORAGE_KEY) !== 'off'; } catch { return true; }
})());
watch(immersive, (value) => {
  try { window.localStorage.setItem(IMMERSIVE_STORAGE_KEY, value ? 'on' : 'off'); } catch { /* 无痕模式等 */ }
  applyImmersiveBodyClass(value);
}, { immediate: true });

/**
 * 沉浸态靠**收起外框**实现, ⛔ 不靠盖住它。
 *
 * 🔴 第一版是「编辑器 position:fixed 盖上去」, 实测坏了两次:
 *   ① 顶栏(z-index 99)盖在编辑器(z-index 1500)上面 —— 祖先链上有栈上下文,
 *      z-index 拉到 9999 都没用, 工具栏按钮点下去命中的是顶栏。
 *      最阴的是**画布宽度量出来是 100%**, 只量尺寸读不出这个缺陷。
 *   ② 改用 Teleport 到 body 解决了层级, 却把内容挪出了组件树:
 *      父组件的 class 被丢掉(20 条警告), 10 个既有测试的 wrapper.find 读空。
 *
 * ⇒ 换成「把 .app-header / 侧边菜单收起来」: 没有覆盖就没有层级之争,
 *   组件树也没动。⛔ 不要再改回覆盖式。
 */
function applyImmersiveBodyClass(on: boolean): void {
  document.body.classList.toggle('workflow-immersive', on);
}
// 离开本页要还原 —— ⛔ 否则整个应用的顶栏和菜单会一直消失。
onUnmounted(() => applyImmersiveBodyClass(false));

/** Esc 退出全屏 —— 盖住导航就必须给一条键盘出口。 */
function onImmersiveEscape(event: KeyboardEvent): void {
  if (event.key !== 'Escape') return;
  // 🔴 只读 BOM 明细抽屉必须**自己**接住这一下: 它刻意不是 el-drawer(原生 div + v-if,
  //    否则 shallowMount 下槽内容不渲染、断言只能读状态变量), 于是下面那句选择器
  //    结构上看不见它 —— 不接住的症状是「Esc 退出了全屏, 抽屉还开着」。
  if (bomDetailVisible.value) {
    closeBomDetail();
    return;
  }
  if (!immersive.value) return;
  // ⛔ 有弹窗/抽屉开着时不抢 Esc: 那一下是用户要关弹窗, 不是要退全屏。
  if (document.querySelector('.el-dialog__wrapper:not([style*="display: none"]), .el-drawer.open, .el-overlay')) return;
  immersive.value = false;
}
onMounted(() => window.addEventListener('keydown', onImmersiveEscape));
onUnmounted(() => window.removeEventListener('keydown', onImmersiveEscape));

const focusAnchorId = ref<string | null>(null);
const focusRemoteIds = ref<Set<string> | null>(null);

/**
 * 生效的聚焦集合。**先与当前 nodes 对账**，对账后为空一律返回 null。
 *
 * [!] 这一句是「孤儿 focus ⇒ 整张画布 5% 透明」的唯一防线：节点重建 / 草稿切换 /
 * 展开收起 / 删除 / undo 之后，旧 id 可能一个都不存在，此时若仍然全局 dim，
 * 用户看到的是一张白图，而且没有任何报错。
 */
const effectiveFocusIds = computed<Set<string> | null>(() => {
  const live = new Set(flowNodes.value.map((node) => node.id));
  return reconcileFocusIds(focusLockedIds.value ?? focusHoverIds.value, live);
});

/** 聚焦一组 owner —— 自动带上它们的全部融合附属（融合就是一体，不许只亮一半）。 */
function focusSetFor(ownerIds: string[]): Set<string> {
  return fusedGroupNodeIds(ownerIds, fusedAttachments.value);
}

/** 悬停回料融合卡片：突出「回料 + 来源工序 + 全部已允许目标工序」及各自附属。 */
function focusReworkWhole(reworkNodeId: string | null): void {
  if (!reworkNodeId) { focusHoverIds.value = null; return; }
  const owners = [reworkNodeId];
  const source = sourceProcessOfRework(flowNodes.value, flowEdges.value, reworkNodeId);
  if (source) owners.push(source);
  owners.push(...selectedTargetProcessIds(flowNodes.value, reworkNodeId));
  focusHoverIds.value = focusSetFor(owners);
  // 悬停回料 ⇒ 锚点是回料自己, 远端是它能回投的那几道工序。
  focusAnchorId.value = reworkNodeId;
  focusRemoteIds.value = new Set(selectedTargetProcessIds(flowNodes.value, reworkNodeId));
}

/**
 * 点工序上的 R 角标 —— 从工序这一端看这段关系, 于是锚点/远端刚好反过来:
 * 锚点是这道工序, 远端是那块回料(它多半在画布另一头)。
 *
 * 再点一次取消。⛔ 与「勾选目标工序」严格无关: 这只改高亮, 一个字段都不写。
 */
function toggleReworkPairPin(processId: string, reworkNodeId: string): void {
  const same = focusLockedIds.value !== null && focusAnchorId.value === processId
    && focusRemoteIds.value?.has(reworkNodeId) === true;
  if (same) { clearFocus(); return; }
  focusLockedIds.value = focusSetFor([processId, reworkNodeId]);
  focusAnchorId.value = processId;
  focusRemoteIds.value = new Set([reworkNodeId]);
}

/** 悬停某一条目标行：只突出「回料 + 来源工序 + 这一道精确目标」及各自附属。 */
function focusReworkTarget(reworkNodeId: string, targetProcessId: string | null): Set<string> | null {
  if (!targetProcessId) return null;
  const owners = [reworkNodeId, targetProcessId];
  const source = sourceProcessOfRework(flowNodes.value, flowEdges.value, reworkNodeId);
  if (source) owners.push(source);
  return focusSetFor(owners);
}

function clearFocus(): void {
  focusHoverIds.value = null;
  focusLockedIds.value = null;
  focusAnchorId.value = null;
  focusRemoteIds.value = null;
  focusLockedTargetId.value = null;
}

/**
 * 把聚焦落到节点的 class 上。⛔ 只降低 opacity，**不从 DOM/拓扑里删除**，也不改布局 ——
 * 删掉会连带改变连线与包围盒，等于让「看一眼」变成一次编辑。
 */
function applyFocusClasses(): void {
  const focus = effectiveFocusIds.value;
  let changed = false;
  for (const node of flowNodes.value) {
    const classes: string[] = [];
    // 🔴 融合附属的 VueFlow 外壳留在 owner 的位置上, 窄条只是被 transform 移走了 ——
    // transform **不改变布局盒**, 所以那个不可见的外壳正好压在 owner 顶部一条带子上,
    // 把「工序 Cell」标题、「编辑工序」按钮和整块可抓取区一起挡住。
    //
    // 2026-09-01 真实鼠标拖动时才撞出来: Playwright 报
    // 「<div data-id="bom-overlay:aux:process:cook"> intercepts pointer events」——
    // 合成事件不走命中测试, 所以之前几轮一次都没发现(形态: 仪器够不着被测行为)。
    //
    // ⇒ 外壳整体不接鼠标, 只有窄条自己接。
    if (isFusedAttachmentNode(node.id)) classes.push('wf-fused-attachment');
    if (completenessTarget.value?.nodeId === node.id) classes.push('wf-completeness-target');
    if (focus && !focus.has(node.id)) classes.push('wf-focus-dim');
    // 🔴 已确认原型：被聚焦的那一对不是「只是没被压暗」，而是**主动亮起**
    //   (同色描边环 + 抬到最上层)。少了这一步，观感就是「整张图变灰」而不是
    //   「这两个是一对」—— owner 反馈的正是这个差别。
    if (focus && focus.has(node.id)) {
      // 远端要的是「看得见它亮了」, 锚点只要不被压暗 —— 见 focusRemoteIds 的注释。
      classes.push(focusRemoteIds.value?.has(node.id) ? 'wf-pair-remote' : 'wf-pair-active');
    }
    const next = classes.length > 0 ? classes.join(' ') : undefined;
    if (node.class !== next) { node.class = next; changed = true; }
    // 配对色写成 CSS 变量, 描边环、R 角标、左侧竖条共用同一个值(⛔ 不各写一份)。
    const pairColor = pairColorForNode(node.id);
    const nextStyle = pairColor ? { '--pair-color': pairColor } : undefined;
    const currentColor = (node.style as Record<string, string> | undefined)?.['--pair-color'];
    if (currentColor !== pairColor) { node.style = nextStyle; changed = true; }
  }
  if (changed) flowNodes.value = [...flowNodes.value];
}

/**
 * 每块回料的 R 编号与配色。
 *
 * 为什么用编号而不是连线：回投是跨工序的远程关系，画成线会让一张多线路的图上
 * 出现十几条横穿画布的回头线。已确认原型的口径是
 * 「回料使用同色 R 编号配对，不绘制永久回头线」。
 */
const reworkPairs = computed<Map<string, ReworkPair>>(
  () => assignReworkPairs(flowNodes.value),
);

/** 这块回料自己的 R 角标；不是回料则为 null。 */
function reworkPairOf(nodeId: string): ReworkPair | null {
  return reworkPairs.value.get(nodeId) ?? null;
}

/** 这道工序上当前被钉住的那个 R 编号；没钉住返回 null（角标据此画成按下态）。 */
function activePairLabelOn(processId: string): string | null {
  if (focusAnchorId.value !== processId || !focusRemoteIds.value) return null;
  for (const pair of reworkPairsOnProcess(processId)) {
    if (focusRemoteIds.value.has(pair.reworkNodeId)) return pair.label;
  }
  return null;
}

/** 这道工序上要显示的 R 角标（哪些回料允许回投到它）。 */
function reworkPairsOnProcess(processId: string): ReworkPair[] {
  return reworkPairsForProcess(flowNodes.value, processId);
}

/**
 * 一个节点在高亮时该用哪个配对色。
 * 回料自己用自己的；目标工序用「打在它身上的第一个」——多块回料共用一道工序时，
 * ⛔ 不混色（混出来的颜色不属于任何一块回料，等于新造了一个没人认识的编号）。
 */
function pairColorForNode(nodeId: string): string | undefined {
  const own = reworkPairs.value.get(nodeId);
  if (own) return own.color;
  return reworkPairsOnProcess(nodeId)[0]?.color;
}

watch(effectiveFocusIds, () => { applyFocusClasses(); });
watch(reworkPairs, () => { applyFocusClasses(); });

function collapsedAuxStorageKey(): string | null {
  const identity = currentLoadedIdentity();
  if (!identity) return null;
  return `cretas:wf-aux-collapsed:${identity.factoryId}:${identity.productTypeId}`;
}

function loadCollapsedAux(): void {
  const key = collapsedAuxStorageKey();
  if (!key) { collapsedAuxProcessIds.value = new Set(); return; }
  try {
    const raw = window.localStorage.getItem(key);
    const parsed = raw ? JSON.parse(raw) : [];
    collapsedAuxProcessIds.value = new Set(Array.isArray(parsed) ? parsed.filter((v) => typeof v === 'string') : []);
  } catch {
    collapsedAuxProcessIds.value = new Set();   // 存储损坏不该把画布带挂
  }
}

/**
 * 收起状态的**唯一集合** —— 辅料 / 包材 / 特殊产出三类共用它, 共用同一个 localStorage 键。
 *
 * ⚠️ 键的形状按类分, 不是随手挑的:
 * - 辅料用**工序节点 id**(历史形状, 已在用户机器上的存量数据就是这个);
 * - 包材用浮层节点 id `bom-overlay:pack:*`;
 * - 特殊产出用它自己的物料节点 id `material:output:*`。
 * 三者前缀天然不冲突, 所以能装进同一个集合而不需要第二份存储(形态 D: 同一个东西两份一定会漂)。
 */
function setFusedCollapsed(collapseKey: string, collapsed: boolean): void {
  const next = new Set(collapsedAuxProcessIds.value);
  if (collapsed) next.add(collapseKey); else next.delete(collapseKey);
  collapsedAuxProcessIds.value = next;
  const key = collapsedAuxStorageKey();
  if (!key) return;
  try {
    window.localStorage.setItem(key, JSON.stringify([...next]));
  } catch { /* 无痕模式/配额满: 本次会话内仍然生效, 不打断用户 */ }
}

/** 辅料收起 —— 键沿用工序节点 id(存量形状), 见 setFusedCollapsed 的说明。 */
function setAuxCollapsed(processNodeId: string, collapsed: boolean): void {
  setFusedCollapsed(processNodeId, collapsed);
}

function isFusedCollapsed(collapseKey: string): boolean {
  return collapsedAuxProcessIds.value.has(collapseKey);
}
// 副产: 同样两份 —— 展示用行 + 编辑用原始行。
const bomOverlayPackagingMaterials = ref<PackagingMaterialOption[]>([]);
const bomOverlayPackagingMaterialsLoaded = ref(false);
let bomOverlayLoadGeneration = 0;
// 辅料编辑弹窗(直接挂 SeasoningBindingDialog, 不新建编辑面 —— 见 task-6-brief.md)
const auxDialogVisible = ref(false);
const auxDialogFactoryId = ref('');
const auxDialogRecipeId = ref('');
const auxDialogProcess = ref<SeasoningProcessView | null>(null);
const auxDialogBinding = ref<SeasoningBindingView | null>(null);
const auxDialogRevision = ref(0);
const auxDialogSubstituteRelations = ref<BomItemSubstituteView[]>([]);

function seasoningSubstituteRelations(relations: BomItemSubstituteView[], binding: SeasoningBindingView | null) {
  if (!binding) return [];
  return relations.filter((relation) =>
    relation.parentKind === 'SEASONING_ITEM' && relation.parentSeasoningItemId === binding.id);
}

function showAuxiliaryEditor(
  factoryId: string, recipeId: string, revision: number, process: SeasoningProcessView,
  binding: SeasoningBindingView | null, relations: BomItemSubstituteView[],
): void {
  auxDialogFactoryId.value = factoryId;
  auxDialogRecipeId.value = recipeId;
  auxDialogRevision.value = revision;
  auxDialogProcess.value = process;
  auxDialogBinding.value = binding;
  auxDialogSubstituteRelations.value = relations;
  auxDialogVisible.value = true;
}
// 包材编辑弹窗(#Task1: 画布上直接挂 PackagingBindingDialog, 不再打开 BOM 抽屉 —— 见
// task-1-brief.md「拆抽屉之前必须先有它」)。
const packagingDialogVisible = ref(false);
const packagingDialogFactoryId = ref('');
const packagingDialogRecipeId = ref('');
const packagingDialogOutputName = ref('');
const packagingDialogProductTypeId = ref('');
const packagingDialogBaseUnit = ref('');
const packagingDialogRow = ref<PackagingRowPayload | null>(null);
const packagingDialogSubstituteRelations = computed<BomItemSubstituteView[]>(() => {
  if (!packagingDialogRow.value) return [];
  const all = bomOverlaySubstitutesByRecipe.value[packagingDialogRecipeId.value] || [];
  return all.filter((relation) =>
    relation.parentKind === 'RECIPE_ITEM' && relation.parentRecipeItemId === packagingDialogRow.value!.id);
});
function usedRawMaterialIdsExcept(nodeId: string): string[] {
  return flowNodes.value
    .filter((node) => node.id !== nodeId && node.data?.kind === 'RAW_MATERIAL')
    .map((node) => String(node.data?.skuId || ''))
    .filter(Boolean);
}
const outputSkuOptions = computed(() => skuOptions.value.filter(
  (option) => classifyOutputSkuCategory(option.productCategory) !== null,
));
// 两级选择器用：把可作产出的 SKU 按分类拆成「半成品」「成品」两组，供物料 Cell 和
// 工序 Cell 产出行共用同一份数据源（WorkflowSkuPicker 组件负责渲染两级分组 UI）。
const semiFinishedSkuOptions = computed(() => skuOptions.value.filter(
  (option) => classifyOutputSkuCategory(option.productCategory) === 'SEMI_FINISHED'
));
const externalSemiInputOptions = computed(() => semiFinishedSkuOptions.value.filter(
  (option) => option.isActive !== false
    && Boolean(option.unit?.trim())
    && workflowReportingUnit('SEMI_FINISHED', option.unit) === 'kg',
));
const finishedGoodSkuOptions = computed(() => skuOptions.value.filter(
  (option) => classifyOutputSkuCategory(option.productCategory) === 'FINISHED_GOOD',
));
const skuSpecifications = computed(() => Object.fromEntries(skuOptions.value.map((option) => [
  option.id,
  { unit: option.unit || '', gramsPerUnit: option.gramsPerUnit ?? null },
])));

const processDialogVisible = ref(false);
const processSourceMaterialId = ref('');
const selectedWorkProcessId = ref('');

// #13: 现场创建工序 + 相似检测防重复建。工序本身不持有业务单位；legacy payload 继承上游端口单位。
const processCreateMode = ref<'existing' | 'create'>('existing');
const creatingProcess = ref(false);
const newProcessForm = ref<{ name: string; processCategory: string; outputKind: 'SEMI_FINISHED' | 'FINISHED_GOOD' }>(
  { name: '', processCategory: '', outputKind: 'SEMI_FINISHED' },
);
function normProcessName(s: string): string { return s.replace(/\s+/g, ''); } // 中文不 lowercase
// 相似 = 同名 / 一个包含另一个 / 共享 >=2 连续字 → 提示复用避免重复建。
const similarProcesses = computed<WorkProcessItem[]>(() => {
  const q = normProcessName(newProcessForm.value.name);
  if (q.length < 2) return [];
  return workProcessOptions.value.filter((p) => {
    const name = normProcessName(p.processName || '');
    if (!name) return false;
    if (name === q || name.includes(q) || q.includes(name)) return true;
    for (let i = 0; i + 2 <= q.length; i += 1) {
      if (name.includes(q.slice(i, i + 2))) return true;
    }
    return false;
  }).slice(0, 6);
});
function reuseSimilarProcess(p: WorkProcessItem): void {
  processCreateMode.value = 'existing';
  selectedWorkProcessId.value = p.id;
}
async function confirmCreateAndAddProcess(): Promise<void> {
  const identity = currentLoadedIdentity();
  const name = newProcessForm.value.name.trim();
  const processCategory = newProcessForm.value.processCategory.trim();
  if (!identity || !name || !processCategory || creatingProcess.value) return;
  if (!workProcessCategories.value.includes(processCategory)) {
    ElMessage.warning('请选择有效的工序类别');
    return;
  }
  creatingProcess.value = true;
  try {
    const payload: Partial<WorkProcessItem> = {
      processName: name,
      processCategory,
      defaultOutputMaterialKind: newProcessForm.value.outputKind,
      isActive: true,
    };
    const response = await createWorkProcess(identity.factoryId, payload);
    if (!response.success || !response.data) {
      ElMessage.error(response.message || '工序创建失败');
      return;
    }
    workProcessOptions.value = [response.data, ...workProcessOptions.value];
    selectedWorkProcessId.value = response.data.id;
    ElMessage.success(`工序「${name}」已创建`);
    confirmAddProcess(); // 用刚建好的工序直接增加后续工序
  } catch (error) {
    console.error('[createWorkProcess] failed', error);
  } finally {
    creatingProcess.value = false;
  }
}
// #2: 「增加后续工序」dialog 里的工序选择支持拼音首字母搜索 (复用 usePinyinFilter)。
const workProcessFilter = usePinyinFilter(
  () => workProcessOptions.value,
  (process) => [process.processName],
);
const handleWorkProcessFilter = workProcessFilter.handleFilter;
const handleWorkProcessVisibleChange = workProcessFilter.handleVisibleChange;
const filteredWorkProcessOptions = workProcessFilter.filtered;
const skuDialogVisible = ref(false);
const creatingSku = ref(false);
const skuBindingTarget = ref<SkuBindingTarget | null>(null);
const skuForm = ref({ name: '', unit: 'kg' });
const quickEditVisible = ref(false);
const quickEditSaving = ref(false);
const quickEditNodeId = ref('');
const quickEditSkuId = ref('');
const quickEditForm = ref({ name: '', unit: 'kg' });
const processEditVisible = ref(false);
const processEditSaving = ref(false);
const processEditNodeId = ref('');
const processEditForm = ref({
  processName: '',
  processCategory: '',
  defaultOutputMaterialKind: 'SEMI_FINISHED' as WorkProcessOutputMaterialKind,
  needsInput: true,
});
let lastGraphIdSeed = 0;
let catalogGeneration = 0;
let writeAccessGeneration = 0;
let createSkuGeneration = 0;
let loadGeneration = 0;
let bomLoadGeneration = 0;
let lastBomLoadKey = '';
let saveGeneration = 0;
let publishGeneration = 0;
let previousPublishCommand: WorkflowPublishCommand | null = null;
let activationLoadGeneration = 0;
let activationMutationGeneration = 0;

const productTypeId = computed(() => props.productTypeId);
const rawOwnerMode = computed(() => props.rawOwnerMode === true);
const derivedWorkflowClassification = computed(() => classifyCanvasTopology(
  // ⛔ 浮层节点(辅料/包材 cell)不是画布拓扑的一部分, 混进去会把
  // rootInputCount/terminalOutputCount 算错, 让「系统研判」标签失真。
  stripBomOverlay(flowNodes.value),
  // 边也要剥。包材浮层边是「真实产出 → bom-overlay:pack:x」, 不剥的话那个真实产出
  // 会被算进 outgoing, classifyWorkflowTopology 的 !outgoing.has(id) 就把它排除出
  // 终端产出计数 —— 结构完整的工艺会被研判成 INCOMPLETE。只剥节点不剥边等于没剥。
  // ⛔ node.data → 拓扑入参的映射搬进了 classifyCanvasTopology, 那里有吃真实 node.data
  // 的用例。留在这里的话「分类器认得字段 / 画布传不到字段」这种断层没有任何测试照得出。
  stripBomOverlayEdges(flowEdges.value),
));
/**
 * 基于画布拓扑给出存放位置建议 —— null = 当前归属已足够明确。
 *
 * 该建议帮助用户在发布前确认目录位置。发布保持当前归属对象、版本谱系和历史身份，
 * 不自动搬迁；生产计划按真实终端产出 SKU 交给既有 resolver 匹配。
 *
 * 单成品提示成品位置；单原料多成品提示主根原料位置；联产/不完整不提出跨对象建议。
 */
const pendingAnchorMove = computed<{ skuId: string; name: string } | null>(() => {
  const cls = derivedWorkflowClassification.value;
  let targetSkuId: string | null = null;
  if (cls.type === 'PRODUCT') targetSkuId = cls.terminalOutputSkuIds[0] ?? null;
  else if (cls.type === 'RAW_SPLIT') targetSkuId = cls.primaryRootSkuId;
  if (!targetSkuId || targetSkuId === props.productTypeId) return null;
  const nameBySku = new Map<string, string>();
  stripBomOverlay(flowNodes.value).forEach((node) => {
    const data = node.data as { skuId?: string; name?: string };
    if (data?.skuId && !nameBySku.has(data.skuId)) nameBySku.set(data.skuId, data.name || data.skuId);
  });
  return { skuId: targetSkuId, name: nameBySku.get(targetSkuId) ?? targetSkuId };
});

const anchorSuggestion = computed(() => {
  const name = visibleWorkflowLabel(pendingAnchorMove.value?.name) || workflowText('production.workflow_apply.unnamed_material');
  const split = derivedWorkflowClassification.value.type === 'RAW_SPLIT';
  if (bomLanguage.value === 'en') {
    return {
      summary: `Suggested location: “${name}”`,
      label: 'Storage location',
      detail: `The system recommends saving this diagram under “${name}” (${split ? 'raw material split' : 'single-output product'}). Publishing preserves the current location, version history and historical identifiers. Production plans use existing routes for the actual final output SKU.`,
    };
  }
  if (bomLanguage.value === 'it') {
    return {
      summary: `Posizione suggerita: «${name}»`,
      label: 'Posizione di salvataggio',
      detail: `Il sistema consiglia di salvare il diagramma sotto «${name}» (${split ? 'suddivisione della materia prima' : 'prodotto con una sola uscita'}). La pubblicazione conserva la posizione attuale, la cronologia delle versioni e gli identificativi storici. I piani di produzione usano i percorsi esistenti per lo SKU effettivo in uscita finale.`,
    };
  }
  return {
    summary: `建议存放在「${name}」`,
    label: '存放位置',
    detail: `系统建议将当前图存放在「${name}」名下（系统研判：${workflowClassificationLabel.value}）。 发布会保留当前存放位置、版本历史和历史身份；生产计划按真实终端产出 SKU 通过既有路线解析。`,
  };
});

// 2026-08-11: 逐产品的「需要动手」现在由成品 Cell 上的气泡就近提示, 顶部不再抢版面自动展开
// —— 只有跨对象的存放位置建议才值得默认展开,
// 因为它不属于任何单个 Cell, 没有别的地方能说。
watch(pendingAnchorMove, (move) => {
  if (move && !bomVersionPanelTouched.value) bomVersionPanelOpen.value = true;
}, { immediate: true });

/**
 * 把画布研判结论抛给外层 —— 顶部那个「存放位置（归属对象）」下拉在**联产**时要改成
 * 只显示「联产」, 不再给一个具体对象 (Steve 2026-08-11 拍板)。
 *
 * ⛔ 为什么由画布抛出而不是 index.vue 自己算: 研判的权威在画布拓扑, 外层再算一份就是
 * 第三份实现(后端 WorkflowTopologyClassifier / 前端 classifyCanvasTopology 已经是两份),
 * 迟早对不上。外层只消费结论。
 */
const emit = defineEmits<{ topologyChange: [type: string] }>();
watch(
  () => derivedWorkflowClassification.value.type,
  (type) => emit('topologyChange', type),
  { immediate: true },
);

/** 顶部「本图产出：A、B」—— 研判结论驱动, 归属对象(存放位置)不参与。 */
const terminalOutputNames = computed(() => terminalOutputLabels(
  stripBomOverlay(flowNodes.value),
  derivedWorkflowClassification.value,
));
const activationWorkflowTypeLabel = computed(() => {
  switch (activation.value?.workflowType) {
    case 'SINGLE_OUTPUT_PRODUCT': return '单产出产品';
    case 'RAW_MATERIAL_SPLIT': return '原料分流';
    case 'JOINT_PRODUCTION': return '联产';
    default: return '';
  }
});
const workflowClassificationLabel = computed(() => {
  if (derivedWorkflowClassification.value.type === 'PRODUCT') return '单产出产品';
  if (derivedWorkflowClassification.value.type === 'RAW_SPLIT') return '原料分流';
  if (derivedWorkflowClassification.value.type === 'JOINT_PRODUCTION') return '联产';
  return activationWorkflowTypeLabel.value || '待完善画布';
});
// #12b 预览历史版本标志 (非空=正在只读预览某历史版本); 提前声明供 canEdit 引用
const previewingVersion = ref<number | null>(null);
/** 历史版本预览里配方读不出来的原因 (空 = 正常); 此时不画任何 BOM 派生的格子, 并在横幅里明说。 */
const bomHistoryNotice = ref('');
// AI 输入默认可见；用户显式收起后仍保留可键盘访问的展开按钮。
const aiCollapsed = ref(false);
const unitReviewPending = ref(false);
// 工艺保密: 无授权的人拿到的是去掉节点的骨架 (带 processSecret 标记)。⛔ 不能当成「还没有工序图」,
// 也不能让他在空画布上保存 —— 后端会 403, 但界面会误导人以为可以重画一张 (F006 验收 2026-10-27)。
const workflowSecretRestricted = ref(false);
const workflowSecretMessage = ref('');
const unitIssues = ref<WorkflowUnitIssue[]>([]);
const completenessIssues = ref<WorkflowCompletenessIssue[]>([]);
const completenessState = ref<'checking' | 'ready' | 'failed'>('checking');
const completenessOpen = ref(false);
const completenessTarget = ref<WorkflowCompletenessIssue | null>(null);
const manualCompletenessInProgress = ref(false);
let completenessTimer: ReturnType<typeof setTimeout> | null = null;
let completenessRequest: AbortController | null = null;
let locatingCompleteness = false;
let pausedAutoSaveGraphKey: string | null = null;
const publishBindingErrors = ref<WorkflowValidationError[]>([]);
const publishBindingAttentionNodeIds = ref<Set<string>>(new Set());
const canEdit = computed(() => (
  props.canWrite
  && !loading.value
  && !catalogLoading.value
  && !publishing.value
  && !publishConfirming.value
  && previewingVersion.value === null   // #12b 预览历史版本时整个画布只读 (不可拖/存/发布, 防止旧版本被当草稿保存发布)
  && loadedCatalogFactoryId.value === props.factoryId
  && loadedCatalogCanWrite.value
  && loadedDefinitionIdentity.value?.factoryId === props.factoryId
  && loadedDefinitionIdentity.value?.productTypeId === props.productTypeId
  && !workflowSecretRestricted.value
));
const canApplyAiDraft = computed(() => props.canUseCanvasAi === true && canEdit.value);
const emptyCanvasDescription = computed(() => (workflowSecretRestricted.value
  ? `${PROCESS_SECRET_LABEL}：${workflowSecretMessage.value || '该产品工艺已设为保密，需要保密负责人授权才能查看和修改'}`
  : '该产品还没有工序图'));
const currentDefinitionIsEnabled = computed(() => (
  definition.value?.status === 'PUBLISHED'
  && activation.value?.enabled === true
  && activation.value.activeWorkflowId === definition.value.id
  && activation.value.activeDefinitionVersion === definition.value.version
));
const publishActionCompleted = computed(() => currentDefinitionIsEnabled.value && !dirty.value);
const editingEnabledWorkflow = computed(() => (
  definition.value?.status === 'PUBLISHED'
  && activation.value?.enabled === true
  && activation.value.activeWorkflowId === definition.value.id
  && activation.value.activeDefinitionVersion === definition.value.version
));
const saveActionLabel = computed(() => workflowText('production.workflow_apply.save_label'));
const publishActionLabel = computed(() => (
  publishActionCompleted.value ? workflowText('production.workflow_apply.applied') : workflowText('production.workflow_apply.apply')
));
const publishDisabledReason = computed(() => {
  if (workflowSecretRestricted.value) return workflowText('production.workflow_apply.secret');
  if (publishConfirming.value || publishing.value) return workflowText('production.workflow_apply.publishing');
  if (manualCompletenessInProgress.value) return workflowText('production.workflow_apply.checking');
  if (!canEdit.value) return workflowText('production.workflow_apply.cannot_publish');
  // 只在“当前显示的版本”已经发布并启用、且没有新的本地草稿改动时禁用。
  // 已启用 v1 但当前定义是 v2 草稿时必须仍可发布 v2。
  if (currentDefinitionIsEnabled.value && !dirty.value) {
    return workflowText('production.workflow_apply.enabled', { version: definition.value?.version });
  }
  if (definition.value?.status === 'PUBLISHED' && !dirty.value) {
    return workflowText('production.workflow_apply.published', { version: definition.value.version });
  }
  if (definition.value && definition.value.status !== 'DRAFT' && !dirty.value) {
    return workflowText('production.workflow_apply.nothing_to_apply');
  }
  if (flowNodes.value.length === 0) return workflowText('production.workflow_apply.empty_canvas');
  const outputContractError = validateWorkflow(currentDefinition(), 'publish')
    .find((error) => error.code === 'OUTPUT_CONTRACT_INVALID');
  if (outputContractError) return workflowText('production.workflow_apply.output_contract');
  return '';
});

/**
 * 「应用到草稿」为什么没生效 —— 返回一句**能指导下一步动作**的中文, 可用时返回 ''。
 *
 * 客户原话:「AI 改完我也看不到区别」。成因是 applyWorkflowAIDraft / buildWorkflowFromSpec
 * 里几条**裸 return**: 条件不满足就直接退出, 不给任何提示。用户点了
 * 「应用 N 道工序到草稿」, 页面毫无反应, 他唯一合理的解释就是「AI 没起作用」。
 *
 * ⛔ 刻意**不**复用 publishDisabledReason 的写法 —— 它把「加载中 / 预览历史版本 /
 * 没权限」三种原因合并成一句「当前正在加载、预览历史版本或没有编辑权限」。
 * 那句话对用户没有可执行动作: 三种原因的下一步完全不同(等一下 / 退出预览 / 找管理员)。
 * 这里逐条拆开, 每条都指向一个具体动作。
 *
 * ⚠️ 顺序是有意的: 先报**用户能自己解决**的(权限/预览/切产品), 再报**等一下就好**的
 * (加载中/发布中)。排在最前面的那个命中必须经得起用户照着去做。
 */
interface AiDraftTargetReady { ok: true; identity: WorkflowIdentity; reason?: undefined }
interface AiDraftTargetBlocked { ok: false; identity?: undefined; reason: string }
type AiDraftTarget = AiDraftTargetReady | AiDraftTargetBlocked;

/**
 * 解析「这次应用打到哪张画布」, 不能应用时给出**唯一**的那条原因。
 *
 * ⚠️ 返回判别联合而不是「原因字符串 + 调用方再取一次 identity」, 是为了让
 * applyWorkflowAIDraft 里只剩**一条**守卫出口。之前那种写法会留下一句
 * `if (!identity) return;` 的收窄用裸 return —— 它永远不会发生, 但静默退出闸
 * 分不出「不会发生」和「忘了提示」, 而分不出就迟早又漏一条。
 */
function resolveAiDraftTarget(sourceIdentity?: WorkflowIdentity): AiDraftTarget {
  const reason = aiDraftBlockReason(sourceIdentity);
  if (reason) return { ok: false, reason };
  const identity = currentLoadedIdentity();
  if (!identity) {
    // aiDraftBlockReason 已经排除了这种情况; 真到了这里说明上面漏判, 也要说话。
    return { ok: false, reason: '画布状态已变化，本次应用未改动任何内容。请刷新页面后重试。' };
  }
  return { ok: true, identity };
}

function aiDraftBlockReason(sourceIdentity?: WorkflowIdentity): string {
  if (!props.canWrite) {
    return '你没有「产品-工序配置」的编辑权限，无法把 AI 结果应用到草稿。请联系工厂管理员开通该模块的写权限。';
  }
  if (!props.canUseCanvasAi) return workflowText('production.workflow_ai.permission_required');
  if (previewingVersion.value !== null) {
    return `当前正在预览历史版本 v${previewingVersion.value}，历史版本是只读的。请先退出预览回到草稿，再点一次「应用到草稿」。`;
  }
  if (publishing.value || publishConfirming.value) {
    return '正在发布 Workflow，此时不能改草稿。请等发布完成后再应用 AI 结果。';
  }
  if (loading.value || catalogLoading.value) {
    return '画布还在加载中。请等加载完成后再点一次「应用到草稿」——这次点击没有改动任何内容。';
  }
  const identity = currentLoadedIdentity();
  if (!identity) {
    return '画布正在切换产品，尚未加载完成。请等当前产品的工序图显示出来后再应用。';
  }
  if (!sourceIdentity) {
    return '这段 AI 结果没有带上产品信息，无法确认它属于哪个产品，已安全跳过。请在 AI 面板里重新提问一次。';
  }
  if (!identitiesMatch(identity, sourceIdentity)) {
    const current = props.productName || identity.productTypeId;
    return `这段 AI 结果是为另一个产品（${sourceIdentity.productTypeId}）生成的，而当前画布是「${current}」。`
      + '为避免把工序画到错的产品上，已跳过。请切换到那个产品再应用，或在当前产品下重新提问。';
  }
  if (!canEdit.value) {
    // 兜底: canEdit 还有别的组成项(目录/定义 identity 未对齐), 上面逐条拆不到时
    // 至少说清「没生效」而不是静默 —— ⛔ 但不要把它当成常规出口。
    return '画布当前不可编辑（正在加载或已切换产品），本次应用未改动任何内容。请刷新页面后重试。';
  }
  return '';
}
const selectedNode = computed(() => flowNodes.value.find((node) => node.id === selectedNodeId.value));
const selectedNodeLabel = computed(() => {
  const selectedCell = selectedCellIds.value.length === 1
    ? flowNodes.value.find((node) => node.id === selectedCellIds.value[0])
    : selectedNode.value;
  const data = selectedCell?.data as Record<string, unknown> | undefined;
  return String(data?.processName || data?.name || (props.productTypeId ? '整个 Workflow' : '未选择产品'));
});
const aiContextLabel = computed(() => {
  if (selectedCellCount.value > 0 || selectedEdgeCount.value > 0) {
    const parts: string[] = [];
    if (selectedCellCount.value > 0) parts.push(`${selectedCellCount.value} 个 Cell`);
    if (selectedEdgeCount.value > 0) parts.push(`${selectedEdgeCount.value} 条线`);
    if (selectedCellCount.value === 1 && selectedEdgeCount.value <= 2) {
      return `当前范围：${selectedNodeLabel.value}`;
    }
    return `当前范围：${parts.join('、')}`;
  }
  return '当前范围：整个 Workflow';
});
const selectedNodeContext = computed<Record<string, unknown>>(() => ({
  productTypeId: props.productTypeId,
  definition: definition.value ? currentDefinition() : null,
  selectedNodeId: selectedNodeId.value || null,
  selectedNode: selectedNode.value ? serializeFlowNode(selectedNode.value) : null,
  selectedNodeIds: selectedCellIds.value,
  selectedNodes: flowNodes.value
    .filter((node) => selectedCellIds.value.includes(node.id))
    .map(serializeFlowNode),
  selectedEdgeIds: selectedEdgeIds.value,
  selectedEdges: flowEdges.value
    .filter((edge) => selectedEdgeIds.value.includes(edge.id))
    .map(serializeFlowEdge),
  graphSummary: {
    nodes: flowNodes.value.length,
    edges: flowEdges.value.length,
  },
}));
const sourceMaterialLabel = computed(() => {
  const node = flowNodes.value.find((candidate) => candidate.id === processSourceMaterialId.value);
  return String(node?.data?.name || '未选择');
});

onMounted(async () => {
  // #8: GSAP context 作用域化 (吸附脉冲), 卸载时 revert; 键盘删边监听
  gsapCtx = gsap.context(() => {}, canvasRef.value || undefined);
  window.addEventListener('keydown', onEditorKeydown);
  await loadEditorWorkspace(true);
});

onUnmounted(() => {
  window.removeEventListener('keydown', onEditorKeydown);
  invalidatePendingAutoSave();
  cancelCompletenessRequest();
  gsapCtx?.revert();
  gsapCtx = null;
});

async function loadEditorWorkspace(loadFactoryCatalogs: boolean): Promise<void> {
  const catalogPromise = loadFactoryCatalogs || loadedCatalogFactoryId.value !== props.factoryId
    ? loadCatalogs()
    : Promise.resolve();

  // 原料 owner 的根节点名称和单位来自原料目录；此模式仍先拿到目录，避免错误回退。
  if (rawOwnerMode.value) await catalogPromise;
  await Promise.all([loadDefinition(), loadActivation()]);

  // 普通产品的画布定义先出现；完整编辑能力在目录就绪后自动开放。
  if (!rawOwnerMode.value) await catalogPromise;
  await loadProductBom();
  if (projectUniqueRawMaterialBindings()) refreshPortMaterialMetadata();
  // 折叠状态按 工厂+产品 存 —— 必须在 identity 确定之后重载, 否则切产品会把上一个产品
  // 的折叠集合套到这一个上(工序节点 id 不同, 表现是"折叠莫名其妙失效/串味")。
  loadCollapsedAux();
  await loadBomOverlayData();
}

/**
 * Fill the real identity of legacy/free-text raw Cells after the catalog and
 * current product BOM have loaded. This is an in-memory hydration projection:
 * it intentionally does not call mutate(), set dirty, or schedule autosave.
 * A later explicit save/publish persists the already-visible identity.
 */
function projectUniqueRawMaterialBindings(): boolean {
  let changed = false;
  flowNodes.value.forEach((node) => {
    if (node.data?.kind !== 'RAW_MATERIAL' || String(node.data?.skuId || '')) return;
    const option = resolveRawMaterialByExactName(
      String(node.data?.name || ''),
      rawMaterialOptions.value,
      bomRawMaterialIdList.value,
    );
    if (!option) return;
    Object.assign(node.data, {
      name: option.name,
      skuId: option.id,
      skuCode: option.code || option.id,
      baseUnit: workflowReportingUnit('RAW_MATERIAL', option.unit || String(node.data?.baseUnit || 'kg')),
      bound: true,
    });
    changed = true;
  });
  return changed;
}

// #11: 每次操作后防抖 ~2.5s 自动保存 (静默 + 保留撤销栈)。用户停手 2.5s 即存;
// 连续操作只会在最后一次后触发。服务端失败后不自动重试同一编辑，避免 500 通知风暴；
// 用户再次编辑会重新排期，手动“保存草稿”也可立即重试。
const AUTO_SAVE_DELAY = 2500;
function invalidatePendingAutoSave(): void {
  if (autoSaveTimer) clearTimeout(autoSaveTimer);
  autoSaveTimer = null;
  autoSaveGeneration += 1;
}

async function withAutoSaveBarrier(operation: () => Promise<void>): Promise<void> {
  autoSaveBarrierDepth += 1;
  invalidatePendingAutoSave();
  try {
    await operation();
  } finally {
    invalidatePendingAutoSave();
    autoSaveBarrierDepth -= 1;
    if (autoSaveBarrierDepth === 0
      && dirty.value
      && previewingVersion.value === null
      && canEdit.value) {
      scheduleAutoSave();
    }
  }
}

function scheduleAutoSave(): void {
  if (autoSaveBarrierDepth > 0
      || (pausedAutoSaveGraphKey !== null && pausedAutoSaveGraphKey === completenessInput.value?.key)) return;
  if (autoSaveTimer) clearTimeout(autoSaveTimer);
  const scheduledGeneration = autoSaveGeneration;
  autoSaveTimer = setTimeout(async () => {
    autoSaveTimer = null;
    if (scheduledGeneration !== autoSaveGeneration || autoSaveBarrierDepth > 0) return;
    // 只读预览 / 不可编辑 → 不存也不重排 (退出预览/恢复编辑后由 mutate 重新排)
    if (previewingVersion.value !== null || !canEdit.value) return;
    if (!dirty.value) return;                                 // 没有未保存改动
    if (saving.value) { scheduleAutoSave(); return; }         // 正在存 → 稍后重试, 不丢
    await saveDraft({ silent: true, preserveHistory: true });
  }, AUTO_SAVE_DELAY);
}
// 每次改动 (dirty 置 true) 都重排防抖定时器 —— 定时器 2.5s 后从"最后一次改动"起算,
// 不再依赖 dirty 的 false→true 一次性 transition (那样一次跳过/失败就永久停摆)。
watch(dirty, (isDirty) => { if (isDirty) scheduleAutoSave(); });
watch(canEdit, (isEditable, wasEditable) => {
  if (isEditable && !wasEditable && dirty.value) scheduleAutoSave();
});
watch(
  () => flowNodes.value
    .filter((node) => node.data?.kind === 'FINISHED_GOOD' && node.data?.skuId)
    .map((node) => String(node.data.skuId))
    .sort()
    .join(','),
  () => { void loadProductBom(); void loadBomOverlayData(); },
);

async function waitForWorkflowSave(timeoutMs = 5000): Promise<boolean> {
  const deadline = Date.now() + timeoutMs;
  while (saving.value && Date.now() < deadline) {
    await new Promise<void>((resolve) => window.setTimeout(resolve, 50));
  }
  return !saving.value;
}

// 2026-08-07: goToBomManagement 已删除。BOM 就在本画布的辅料 / 包材 cell 上,
// 旧 BOM 菜单入口 8-05 已摘, 画布内也不再保留任何跳去那个页面的通道。
// 反向断言见 __tests__/legacyBomEntryRetired.source.spec.ts。

/**
 * 导出工艺与 BOM 为 Excel（2026-09-05，会议 [14:18]/[14:48]/[28:07] 要了三次）。
 *
 * ⛔ 只导**当前这一个成品**已发布的那一版 —— 与画布上正看着的是同一个对象。
 *    导全厂是后端 API 的能力（不传 productTypeIds），但从画布点的时候，
 *    人期待拿到的是眼前这张图，⛔ 不是一份全厂大表。
 */
const exportingBom = ref(false);
async function exportWorkflowBomToExcel(): Promise<void> {
  const identity = currentLoadedIdentity();
  if (!identity) return;
  exportingBom.value = true;
  try {
    const resp = await exportWorkflowBom(identity.factoryId, [identity.productTypeId]);
    const blob = new Blob([resp.data], {
      type: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    // ⛔ 不用 toISOString().slice(0,10): 那是 UTC 日。后端全线 GMT+8, 本地 9-06 00:30
    //    导出会写成 2026-09-05 —— 差一天, 而客户是拿这个文件名当存档日期的。
    //    (这一处是 noUtcDayTruncation 那道棘轮闸抓到的, 不是我自己看出来的)
    a.download = `工艺与BOM_${toDateString(new Date())}.xlsx`;
    a.click();
    URL.revokeObjectURL(url);
    ElMessage.success('已导出');
  } catch (error) {
    console.error('[ProductProcessWorkflow] exportWorkflowBom failed', error);
    // ⛔ 不吞错: 导出失败而界面无反应, 用户会以为浏览器拦了下载, 然后反复点
    ElMessage({
      message: `导出失败：${(error as Error)?.message || error}`,
      type: 'error',
      duration: 0,
      showClose: true,
    });
  } finally {
    exportingBom.value = false;
  }
}

// #12b: 版本记录浏览
async function openVersionDrawer(): Promise<void> {
  const identity = currentLoadedIdentity();
  if (!identity) return;
  versionDrawerVisible.value = true;
  versionLoading.value = true;
  try {
    const resp = await listProductProcessWorkflowVersions(identity.factoryId, identity.productTypeId);
    versionList.value = resp.success && Array.isArray(resp.data) ? resp.data : [];
  } catch (error) {
    console.error('[ProductProcessWorkflow] listVersions failed', error);
    versionList.value = [];
  } finally {
    versionLoading.value = false;
  }
}

function workflowPlanStatusLabel(status: string | null): string {
  const labels: Record<string, string> = {
    PREPARED: '准备中',
    PENDING: '待执行',
    IN_PROGRESS: '进行中',
    PAUSED: '已暂停',
    PENDING_WAREHOUSE_RECEIPT: '待成品入库',
    COMPLETED: '已完成',
    CANCELLED: '已取消',
  };
  return status ? (labels[status] || status) : '状态未知';
}

async function previewVersion(v: WorkflowVersionSummary): Promise<void> {
  const identity = currentLoadedIdentity();
  if (!identity) return;
  try {
    const resp = await getProductProcessWorkflowVersion(identity.factoryId, identity.productTypeId, v.definitionVersion);
    if (!resp.success || !resp.data) { ElMessage.error('加载该版本失败'); return; }
    hydrate(resp.data);
    previewingVersion.value = v.definitionVersion;
    dirty.value = false; // 预览历史版本不算改动, 不触发自动保存 (否则会把旧版覆盖当前草稿)
    versionDrawerVisible.value = false;
    bomHistoryNotice.value = '';
    await loadBomOverlayData(); // 配方格子改读钉在这个历史版本上的配方 (D-S2-11)
    await fitCanvas();
  } catch (error) {
    console.error('[ProductProcessWorkflow] getVersion failed', error);
  }
}
async function exitVersionPreview(): Promise<void> {
  previewingVersion.value = null;
  bomHistoryNotice.value = '';
  await loadDefinition(); // 回到当前草稿/最新版本
  await loadBomOverlayData(); // 配方格子从历史快照换回当前配方
  await fitCanvas();
}
async function restorePreviewAsDraft(): Promise<void> {
  const identity = currentLoadedIdentity();
  if (!identity || previewingVersion.value === null) return;
  // Keep the historical graph, but reload the server's current envelope first. Saving with
  // the historical row's lockVersion races or conflicts with an existing DRAFT and can discard
  // the restore intent.
  const historicalGraph = currentDefinition();
  try {
    const current = await getProductProcessWorkflow(identity.factoryId, identity.productTypeId);
    if (!current.success || !current.data || !definitionMatchesIdentity(current.data, identity)) {
      ElMessage.error('当前 Workflow 草稿加载失败，历史版本仍保持只读预览');
      return;
    }
    hydrate({
      ...toPlainWorkflowValue(current.data),
      nodes: historicalGraph.nodes,
      edges: historicalGraph.edges,
      viewport: historicalGraph.viewport,
    });
    previewingVersion.value = null;
    bomHistoryNotice.value = '';
    dirty.value = true;
    void loadBomOverlayData(); // 恢复成草稿后配方格子换回当前配方
    ElMessage.success('已将该历史版本恢复为当前草稿，正在自动保存');
  } catch (error) {
    console.error('[ProductProcessWorkflow] restore preview failed', error);
  }
}

watch(() => [props.factoryId, props.productTypeId] as const, async (next, previous) => {
  if (next[0] === previous[0] && next[1] === previous[1]) return;
  invalidateWriteDialogs();
  // 产品/工厂切换先失效旧的只读上下文，避免异步加载期间把旧行当成新对象继续编辑。
  closeBomDetail(false);
  invalidateBomOverlayCaches();
  refreshBomOverlay();
  clearPublishBindingErrors();
  workflowBomSyncPreflight.value = null;
  previewingVersion.value = null;   // #12b fix: 切产品必退出历史版本预览 (否则横幅粘住 + 新产品自动保存被抑制)
  await loadEditorWorkspace(next[0] !== previous[0]);
});

function invalidateWriteDialogs(): void {
  writeAccessGeneration += 1;
  auxDialogVisible.value = false;
  packagingDialogVisible.value = false;
  clearAuxOwnerPicker();
  processDialogVisible.value = false;
  skuDialogVisible.value = false;
  quickEditVisible.value = false;
  processEditVisible.value = false;
  quickEditSaving.value = false;
  processEditSaving.value = false;
}

watch(() => props.canWrite, () => {
  invalidateWriteDialogs();
  void loadCatalogs();
}, { flush: 'sync' });

async function loadCatalogs(): Promise<void> {
  const generation = ++catalogGeneration;
  const factoryId = props.factoryId;
  const canWrite = props.canWrite;
  invalidateCatalogs();
  if (!factoryId) return;
  catalogLoading.value = true;
  try {
    const unitCatalogRequest = getUnitCatalog(factoryId).catch((error: unknown): null => {
      console.error('[ProductProcessWorkflow] unit catalog loading failed; using built-in scientific units', error);
      return null;
    });
    const [processResponse, categoryResponse, productResponse, rawResponse, segmentResponse, unitCatalogResponse] = await Promise.all([
      getActiveWorkProcesses(factoryId),
      getWorkProcessCategories(factoryId),
      // 精简「选项」端点 (7 字段: id/name/code/unit/specification/productCategory/isActive + @Cacheable) —
      // SkuOption 只需这些字段; 避开重 DTO 的 ~3s/422KB 全量加载 (顶部选择器已先命中缓存, 这里秒回)。
      get<{ content: SkuOption[] }>(`/${factoryId}/product-types/options`),
      get<RawMaterialPickerOption[]>(`/${factoryId}/raw-material-types/active`),
      // 分类树只供编辑选择器使用，服务端要求写权限；只读画布使用已有行和单位档案。
      canWrite ? get<MaterialSegmentNode[]>(`/${factoryId}/material-segments/tree`) : null,
      unitCatalogRequest,
    ]);
    if (!isCurrentCatalogLoad(generation, factoryId)) return;
    if (!processResponse.success
      || !Array.isArray(processResponse.data)
      || !categoryResponse.success
      || !Array.isArray(categoryResponse.data)
      || !productResponse.success
      || !Array.isArray(productResponse.data?.content)
      || !rawResponse.success
      || !Array.isArray(rawResponse.data)
      || (canWrite && (!segmentResponse?.success || !Array.isArray(segmentResponse.data)))) {
      throw new Error('Workflow catalog response is incomplete');
    }
    workProcessOptions.value = processResponse.data;
    workProcessCategories.value = categoryResponse.data;
    skuOptions.value = productResponse.data.content.map((option) => ({
      ...option,
      detailLoaded: Object.prototype.hasOwnProperty.call(option, 'gramsPerUnit'),
    }));
    rawMaterialOptions.value = rawResponse.data.filter(isRawMaterialOption);
    // 🔴 单位上下文要的是「档案里**每一个**物料的主单位」, 与它是不是「原料」无关。
    //    rawMaterialOptions 被 isRawMaterialOption 按 `category === '原料'` 过滤过 ——
    //    副产/调料/包材一个都进不来, 而它们都可能被节点当 SKU 用。
    //    ⇒ 单独留一份未过滤的, 只喂 unitContext, 不影响原料选择器。
    materialArchiveForUnits.value = rawResponse.data.map((row) => ({
      id: String((row as { id?: unknown }).id ?? ''),
      unit: String((row as { unit?: unknown }).unit ?? ''),
    })).filter((row) => row.id && row.unit);
    rawMaterialSegments.value = segmentResponse ? buildRawMaterialSegmentTree(segmentResponse.data) : [];
    if (unitCatalogResponse?.success && Array.isArray(unitCatalogResponse.data)) {
      unitCatalog.value = unitCatalogResponse.data;
    } else {
      unitCatalog.value = [];
      ElMessage.warning('系统单位目录加载失败，当前仅使用内建质量、体积和长度换算规则');
    }
    loadedCatalogFactoryId.value = factoryId;
    loadedCatalogCanWrite.value = canWrite;
    void reconcileLoadedUnits();
  } catch (error) {
    if (!isCurrentCatalogLoad(generation, factoryId)) return;
    invalidateCatalogs();
    console.error('[ProductProcessWorkflow] catalog loading failed', error);
    ElMessage.error('Workflow 所需的工序或 SKU 字典加载失败');
  } finally {
    if (isCurrentCatalogLoad(generation, factoryId)) {
      catalogLoading.value = false;
    }
  }
}

function invalidateCatalogs(): void {
  catalogLoading.value = false;
  loadedCatalogFactoryId.value = null;
  loadedCatalogCanWrite.value = false;
  workProcessOptions.value = [];
  workProcessCategories.value = [];
  skuOptions.value = [];
  rawMaterialOptions.value = [];
  materialArchiveForUnits.value = [];
  rawMaterialSegments.value = [];
  unitCatalog.value = [];
}

function isCurrentCatalogLoad(generation: number, factoryId: string): boolean {
  return generation === catalogGeneration && factoryId === props.factoryId;
}

function unitContext(): WorkflowUnitContext {
  const products: WorkflowUnitContext['products'] = {};
  // 🔴 2026-09-01 本机两次实测出来的缺口, 第二次才把范围看全:
  //
  //   第一次: 副产 Cell 绑的是物料档案里 isByproduct=true 的那些, 而 rawMaterialOptions
  //           被 isRawMaterialOption 按 `category === '原料'` 过滤过 —— 副产进不来。
  //   第二次: 换成一个 category='调料' 的物料当副产用, **同样**查不到单位。
  //
  // ⇒ 根因不是「副产这一类漏了」, 是**按业务分类过滤过的列表不该当作单位来源**:
  //   副产/调料/包材都可能被节点当 SKU 用, 而它们的 category 都不是「原料」。
  //
  // 后果不是「显示不好看」, 是**整张工艺图存不了也发不了**:
  // reconcileWorkflowUnits 找不到主单位 ⇒ 报「SKU RM-xxx 缺少规范主单位，请先维护
  // SKU 单位后再发布」—— 而那个物料**明明有 unit='kg'**, 用户照提示去档案只会发现单位是好的。
  //
  // ⛔ 修法不是把物料的 category 揉成「原料」(那是改数据迁就代码);
  //    也不是逐类往里加池子(加一类漏一类) —— 是喂一份**未按业务分类过滤**的档案。
  [...skuOptions.value, ...materialArchiveForUnits.value]
    .forEach((option) => {
    if (!option.id || !option.unit) return;
    products[option.id] = {
      productTypeId: option.id,
      primaryUnit: option.unit,
      conversions: [],
    };
  });
  return { products, catalog: unitCatalog.value };
}

async function ensureSkuDetail(skuId: string): Promise<SkuOption | undefined> {
  const option = skuOptions.value.find((candidate) => candidate.id === skuId);
  if (!option || option.detailLoaded) return option;
  const response = await get<SkuOption>(`/${props.factoryId}/product-types/${skuId}`);
  if (!response.success || !response.data) return option;
  Object.assign(option, response.data, { detailLoaded: true });
  skuOptions.value = [...skuOptions.value];
  return option;
}

async function ensureBoundSkuDetails(): Promise<void> {
  const skuIds = [...new Set(flowNodes.value
    .filter((node) => node.data?.kind === 'SEMI_FINISHED' || node.data?.kind === 'FINISHED_GOOD')
    .map((node) => String(node.data?.skuId || ''))
    .filter(Boolean))];
  await Promise.all(skuIds.map((skuId) => ensureSkuDetail(skuId)));
}

function unitIssueForNode(nodeId: string): string | undefined {
  return unitIssues.value.find((issue) => issue.nodeId === nodeId)?.message;
}

function publishBindingErrorForNode(nodeId: string): string | undefined {
  return publishBindingErrors.value.find((error) => error.nodeId === nodeId)?.message;
}

function clearPublishBindingErrors(): void {
  publishBindingErrors.value = [];
  publishBindingAttentionNodeIds.value = new Set();
}

function clearPublishBindingError(nodeId: string): void {
  publishBindingErrors.value = publishBindingErrors.value.filter((error) => error.nodeId !== nodeId);
  if (publishBindingAttentionNodeIds.value.has(nodeId)) {
    const next = new Set(publishBindingAttentionNodeIds.value);
    next.delete(nodeId);
    publishBindingAttentionNodeIds.value = next;
  }
}

function acknowledgePublishBindingError(nodeId: string): void {
  if (!publishBindingAttentionNodeIds.value.has(nodeId)) return;
  const next = new Set(publishBindingAttentionNodeIds.value);
  next.delete(nodeId);
  publishBindingAttentionNodeIds.value = next;
}

async function markPublishBindingErrors(errors: WorkflowValidationError[]): Promise<void> {
  publishBindingErrors.value = errors.filter(
    (error): error is WorkflowValidationError & { nodeId: string } => (
      error.code === 'SKU_REQUIRED' && typeof error.nodeId === 'string'
    ),
  );
  publishBindingAttentionNodeIds.value = new Set(
    publishBindingErrors.value.map((error) => error.nodeId as string),
  );
  await focusFirstPublishBindingError();
}

async function focusFirstPublishBindingError(): Promise<void> {
  const targetId = publishBindingErrors.value.find((error) => (
    error.nodeId && flowNodes.value.some((node) => node.id === error.nodeId)
  ))?.nodeId;
  if (!targetId) return;
  selectedNodeId.value = targetId;
  const target = flowNodes.value.find((node) => node.id === targetId);
  if (!target) return;
  await nextTick();
  await fitView({ nodes: [target.id], padding: 0.48, duration: 420, maxZoom: 1.15 });
}

function rememberUnitIssues(issues: WorkflowUnitIssue[]): void {
  unitIssues.value = issues;
}

async function reconcileLoadedUnits(): Promise<void> {
  const identity = currentLoadedIdentity();
  if (!identity || loadedCatalogFactoryId.value !== identity.factoryId || !definition.value) return;
  if (!isLoadedIdentityCurrent(identity)) return;
  const current = currentDefinition();
  const result = reconcileWorkflowUnits(current, unitContext());
  rememberUnitIssues(result.errors);
  const unitsChanged = JSON.stringify(result.definition) !== JSON.stringify(current);
  if (definition.value.status === 'PUBLISHED') {
    // Opening a published Workflow is read-only. The backend marker is broad and may be stale;
    // current catalog reconciliation is authoritative. Never fork/save a draft merely by viewing.
    unitReviewPending.value = result.errors.length > 0 || unitsChanged;
    if (result.errors.length > 0) showUnitIssues(result.errors);
    return;
  }
  if (unitsChanged) {
    hydrate(result.definition);
    // 未存过的起步图: 单位校正只改本地预览, 不触发自动保存 (见 loadDefinition)。
    if (definition.value?.id) dirty.value = true;
  }
}

async function reconcileForPersistence(
  identity: WorkflowIdentity,
  showErrors: boolean,
): Promise<ProductProcessWorkflowDefinition | null> {
  // ⚠️ 这里**不再**需要等副产池: 单位来源已换成随目录一起加载的 materialArchiveForUnits,
  //    不依赖那个懒加载的池子(它现在只服务副产下拉)。
  let current = currentDefinition();
  for (let attempt = 0; attempt < 3; attempt += 1) {
    const seq = editSeq;
    if (!isLoadedIdentityCurrent(identity)) return null;
    current = currentDefinition();
    if (seq === editSeq) break;
    if (attempt === 2) {
      if (showErrors) ElMessage.warning(workflowText('production.workflow_apply.unit_check_changed'));
      return null;
    }
  }
  const result = reconcileWorkflowUnits(current, unitContext());
  rememberUnitIssues(result.errors);
  if (result.errors.length > 0) {
    if (showErrors) showUnitIssues(result.errors);
    return null;
  }
  if (JSON.stringify(result.definition) !== JSON.stringify(current)) {
    hydrate(result.definition);
    dirty.value = true;
  }
  return result.definition;
}

function showUnitIssues(issues: WorkflowUnitIssue[]): void {
  void ElMessageBox.alert(
    issues.slice(0, 8).map((issue) => `• ${issue.message}`).join('\n'),
    workflowText('production.workflow_apply.unit_check_failed'),
    { type: 'warning' },
  );
}

async function loadDefinition(): Promise<void> {
  const generation = ++loadGeneration;
  const identity = {
    factoryId: props.factoryId,
    productTypeId: props.productTypeId,
  };
  const productName = props.productName;
  invalidateLoadedDefinition();
  if (!identity.factoryId || !identity.productTypeId) {
    return;
  }
  loading.value = true;
  try {
    const response = await getProductProcessWorkflow(identity.factoryId, identity.productTypeId);
    if (!isCurrentLoad(generation, identity)) return;
    let nextDefinition = response.success ? response.data : null;
    // 工艺保密: 无授权的人拿到的是只有 id / 版本 / processSecret 的摘要, 连 nodes / edges 数组都没有 ——
    // ⛔ 必须在 hydrate 之前截住, 否则 hydrate 读 nodes.map 崩掉, 页面停在「该产品还没有工序图」
    // (F006 反向验收 2026-10-27)。画布保持空, 显示「已保密」, 编辑按钮由 canEdit 锁住。
    if (nextDefinition && isProcessSecretRow(nextDefinition)) {
      workflowSecretRestricted.value = true;
      workflowSecretMessage.value = processSecretMessage(nextDefinition);
      loadedDefinitionIdentity.value = identity;
      return;
    }
    if (!nextDefinition) {
      let legacyProcesses: Parameters<typeof createWorkflowFromLegacy>[0]['processes'] = [];
      if (!rawOwnerMode.value) {
        const legacyResponse = await getProductWorkProcesses(identity.factoryId, identity.productTypeId);
        if (!isCurrentLoad(generation, identity)) return;
        legacyProcesses = legacyResponse.success && Array.isArray(legacyResponse.data)
          ? legacyResponse.data
          : [];
      }
      nextDefinition = createWorkflowFromLegacy({
        productTypeId: identity.productTypeId,
        productName: productName || identity.productTypeId,
        processes: legacyProcesses,
      });
    }
    if (rawOwnerMode.value) {
      const owner = rawMaterialOptions.value.find((item) => item.id === identity.productTypeId);
      const roots = nextDefinition.nodes.filter((node) => node.kind === 'RAW_MATERIAL');
      if (roots.length === 1) {
        roots[0].data = {
          ...roots[0].data,
          name: owner?.name || productName || identity.productTypeId,
          skuId: identity.productTypeId,
          skuCode: owner?.code || identity.productTypeId,
          baseUnit: workflowReportingUnit('RAW_MATERIAL', owner?.unit || 'kg'),
          bound: true,
        };
      }
    }
    if (!definitionMatchesIdentity(nextDefinition, identity)) {
      throw new Error('Workflow definition identity does not match the requested product');
    }
    unitReviewPending.value = nextDefinition.unitReviewRequired === true;
    workflowSecretRestricted.value = isProcessSecretRow(nextDefinition);
    workflowSecretMessage.value = processSecretMessage(nextDefinition);
    const inputSelectionMigrated = hydrate(nextDefinition);
    loadedDefinitionIdentity.value = identity;
    await ensureBoundSkuDetails();
    if (!isCurrentLoad(generation, identity)) return;
    // 还没有存过图的产品: 画布上那张起步图只是本地预览, ⛔ 不标 dirty —— 标了就会在 2.5s 后被
    // 自动保存成一张草稿, 「打开看一眼」就往库里写一行 (F006 每看一个没图的成品就多一张
    // 「草稿 v1 · 待完善画布」, 2026-10-25)。用户真正改动后照常 dirty + 自动保存;
    // 不改也能手动点保存 (见 unsavedNewDefinition)。与下方「已发布图只看不 fork」同一原则。
    dirty.value = Boolean(nextDefinition.id) && inputSelectionMigrated;
    await reconcileLoadedUnits();
    await nextTick();
    if (!isCurrentLoad(generation, identity)) return;
    if (nextDefinition.id) {
      await setViewport(nextDefinition.viewport);
    } else if (flowNodes.value.length > 0) {
      await fitCanvas();
    }
  } catch (error) {
    if (!isCurrentLoad(generation, identity)) return;
    invalidateLoadedDefinition(false);
    console.error('[ProductProcessWorkflow] definition loading failed', error);
    ElMessage.error('Workflow 图定义加载失败');
  } finally {
    if (isCurrentLoad(generation, identity)) {
      loading.value = false;
    }
  }
}

function invalidateLoadedDefinition(invalidatePersistence = true): void {
  invalidateBomOverlayCaches();
  loading.value = false;
  loadedDefinitionIdentity.value = null;
  definition.value = null;
  workflowBomSyncPreflight.value = null;
  unitReviewPending.value = false;
  workflowSecretRestricted.value = false;
  workflowSecretMessage.value = '';
  unitIssues.value = [];
  cancelCompletenessRequest();
  completenessIssues.value = [];
  completenessState.value = 'checking';
  completenessOpen.value = false;
  completenessTarget.value = null;
  pausedAutoSaveGraphKey = null;
  flowNodes.value = [];
  flowEdges.value = [];
  dirty.value = false;
  selectedNodeId.value = '';
  history.value = [];
  dragStartSnapshot.value = null;
  processDialogVisible.value = false;
  skuDialogVisible.value = false;
  quickEditVisible.value = false;
  quickEditNodeId.value = '';
  quickEditSkuId.value = '';
  processEditVisible.value = false;
  processEditNodeId.value = '';
  bomMissingProducts.value = [];
  bomEmptyProducts.value = [];
  activeBomByProduct.value = {};
  skuBindingTarget.value = null;
  if (invalidatePersistence) {
    createSkuGeneration += 1;
    saveGeneration += 1;
    publishGeneration += 1;
    creatingSku.value = false;
    saving.value = false;
    publishing.value = false;
  }
}

function isCurrentLoad(generation: number, identity: WorkflowIdentity): boolean {
  return generation === loadGeneration
    && identity.factoryId === props.factoryId
    && identity.productTypeId === props.productTypeId;
}

function definitionMatchesIdentity(
  candidate: ProductProcessWorkflowDefinition,
  identity: WorkflowIdentity,
): boolean {
  return (!candidate.factoryId || candidate.factoryId === identity.factoryId)
    && (!candidate.productTypeId || candidate.productTypeId === identity.productTypeId);
}

function canonicalizeWorkflowValue(value: unknown): unknown {
  if (Array.isArray(value)) {
    return value.map((item) => canonicalizeWorkflowValue(item));
  }
  if (value !== null && typeof value === 'object') {
    return Object.keys(value as Record<string, unknown>)
      .sort()
      .reduce<Record<string, unknown>>((result, key) => {
        result[key] = canonicalizeWorkflowValue(
          (value as Record<string, unknown>)[key],
        );
        return result;
      }, {});
  }
  return value;
}

function samePersistedWorkflowGraph(
  left: ProductProcessWorkflowDefinition,
  right: ProductProcessWorkflowDefinition,
): boolean {
  return JSON.stringify(canonicalizeWorkflowValue({
    schemaVersion: left.schemaVersion,
    nodes: left.nodes,
    edges: left.edges,
    viewport: left.viewport,
  })) === JSON.stringify(canonicalizeWorkflowValue({
    schemaVersion: right.schemaVersion,
    nodes: right.nodes,
    edges: right.edges,
    viewport: right.viewport,
  }));
}

async function loadActivation(): Promise<void> {
  const generation = ++activationLoadGeneration;
  ++activationMutationGeneration;
  activationChanging.value = false;
  const identity: WorkflowIdentity = {
    factoryId: props.factoryId,
    productTypeId: props.productTypeId,
  };
  activation.value = null;
  if (!identity.factoryId || !identity.productTypeId) return;
  try {
    const response = await getProductProcessWorkflowActivation(
      identity.factoryId,
      identity.productTypeId,
    );
    if (generation !== activationLoadGeneration || !propsMatchIdentity(identity)) return;
    const candidate = response.success ? response.data : null;
    activation.value = candidate && activationMatchesIdentity(candidate, identity)
      ? candidate
      : null;
  } catch (error) {
    if (generation !== activationLoadGeneration || !propsMatchIdentity(identity)) return;
    console.error('[ProductProcessWorkflow] activation loading failed', error);
    activation.value = null;
  }
}

/**
 * #3: 拉该产品的 BOM 原辅料清单，供原料 Cell picker 做「BOM 原料优先」分组。
 * Per-product (随 productTypeId 变化), 与 loadCatalogs 的全厂字典缓存粒度不同,
 * 所以是独立的 loader, 复用 loadDefinition/loadActivation 同款的 generation 防
 * race 写法。BOM 为空是正常业务状态 (产品尚未配置 BOM), 不当错误处理; 只有请求
 * 本身失败才 console.error + 保持空列表 (picker 会退化成"全部原料一组", 不阻断
 * 编辑器其它功能)。
 */
async function loadProductBom(options: { force?: boolean } = {}): Promise<void> {
  const factoryId = props.factoryId;
  const ownerId = props.productTypeId;
  const graphOutputs = flowNodes.value
    .filter((node) => node.data?.kind === 'FINISHED_GOOD' && node.data?.skuId)
    .map((node) => ({ id: String(node.data.skuId), name: String(node.data.name || node.data.skuId) }));
  // BOM 目标由画布产出决定；只有旧图尚无产出时才用非原料锚点兼容加载。
  const targets = graphOutputs.length > 0
    ? graphOutputs
    : rawOwnerMode.value ? [] : [{ id: ownerId, name: props.productName || ownerId }];
  const uniqueTargets = targets.filter((target, index, list) =>
    list.findIndex((candidate) => candidate.id === target.id) === index);
  const loadKey = `${factoryId}:${ownerId}:${uniqueTargets.map((target) => target.id).sort().join(',')}`;
  if (!options.force && loadKey === lastBomLoadKey) return;
  lastBomLoadKey = loadKey;
  const generation = ++bomLoadGeneration;
  productBomItems.value = [];
  bomMissingProducts.value = [];
  bomEmptyProducts.value = [];
  activeBomByProduct.value = {};
  if (!factoryId || !ownerId) return;
  if (uniqueTargets.length === 0) return;
  try {
    const responses = await Promise.all(uniqueTargets.map(async (target) => {
      try {
        return {
          target,
          response: await get<BomRecipeDetailOption>(
            `/${factoryId}/bom/recipes/by-product/${target.id}/current`,
            { _silent: true },
          ),
        };
      } catch {
        return { target, response: null };
      }
    }));
    if (generation !== bomLoadGeneration
      || props.factoryId !== factoryId
      || props.productTypeId !== ownerId) return;
    const allItems: BomRecipeItemOption[] = [];
    const missing: BomProductTarget[] = [];
    const empty: BomProductTarget[] = [];
    const activeBomMap: Record<string, ActiveBomRevision> = {};
    responses.forEach(({ target, response }) => {
      // 「有没有生效配方」的判据 = **读不读得出版本号**, 与 UI 显示 `BOM 生效 v{n}` 同源。
      // ⛔ 不能只做 Boolean(response.data): 空数组 [] 在 JS 里是 truthy, 接口"什么都没有"
      //    时会被判成"有配方", 于是又变回一句说不准的话 —— 这正是本次要修的那类错。
      const activeRecipe = response?.success && response.data && !Array.isArray(response.data)
        ? response.data
        : null;
      const hasActiveRecipe = activeRecipe?.version != null;
      const items = response?.success && Array.isArray(response.data?.items)
        ? response.data.items
        : [];
      allItems.push(...items);
      // 「没有生效 BOM」与「生效 BOM 是空配方」必须分开 —— 见 bomMissingProducts 注释。
      if (!hasActiveRecipe) missing.push(target);
      else if (items.length === 0) empty.push(target);
      if (activeRecipe) {
        activeBomMap[target.id] = {
          version: activeRecipe.version,
          workflowId: activeRecipe.workflowId,
          workflowDefinitionVersion: activeRecipe.workflowDefinitionVersion,
          workflowRevisionId: activeRecipe.workflowRevisionId,
          workflowRevisionHash: activeRecipe.workflowRevisionHash,
        };
      }
    });
    productBomItems.value = allItems;
    bomMissingProducts.value = missing;
    bomEmptyProducts.value = empty;
    activeBomByProduct.value = activeBomMap;
  } catch (error) {
    if (generation !== bomLoadGeneration
      || props.factoryId !== factoryId
      || props.productTypeId !== ownerId) return;
    console.error('[ProductProcessWorkflow] BOM items loading failed (raw material picker falls back to a single unsorted group)', error);
  }
}

/**
 * 加载画布上辅料/包材 cell 需要的 BOM 数据 —— 按终端产出(FINISHED_GOOD 节点的
 * skuId)逐个拿当前生效配方(bomRecipeApi.getCurrentByProduct), 从其中筛出
 * PACKAGING 类目行做包材 cell; 再按拿到的 recipeId 逐个拉工序调料工作台
 * (bomSeasoningApi.getWorkspace)与替代物料关系(bomRecipeApi.listSubstitutes),
 * 供辅料 cell 与「打开辅料详情」编辑弹窗共用同一份数据, 避免打开弹窗时二次请求。
 *
 * 完成后调用 refreshBomOverlay() 把结果注入画布 —— hydrate() 内部也会调用它
 * (用当时已缓存的数据), 两处配合: hydrate 保证"浮层结构一定在", 这里保证
 * "浮层内容随 BOM 数据变化刷新"。
 */
/**
 * @param options.afterUserEdit 这次重载是不是**用户刚改完辅料/包材**触发的。
 *   ⛔ 这个参数不是可有可无的开关, 它决定「改克数会不会产生新工艺版本」:
 *   加载期 hydrate 不能置 dirty(否则打开一张图就变成有未保存改动),
 *   但用户改完之后必须置 —— 否则数据进了定义、hash 也覆盖它, 却因为没人
 *   把图标记成 dirty 而永远不会被保存成新版本。两头都对、中间断掉。
 */
async function loadBomOverlayData(options: {
  afterUserEdit?: boolean;
  /** ensure-draft 刚返回的精确草稿。版本列表 GET 可能仍命中旧响应，不能因此丢掉它。 */
  preferredDraft?: BomRecipeSummary;
} = {}): Promise<void> {
  const factoryId = props.factoryId;
  const identity: WorkflowIdentity = {
    factoryId,
    productTypeId: props.productTypeId,
  };
  const finishedNodes = flowNodes.value.filter((node) => node.data?.kind === 'FINISHED_GOOD' && node.data?.skuId);
  const targets = finishedNodes.map((node) => ({ nodeId: node.id, skuId: String(node.data.skuId) }));
  const uniqueSkuIds = [...new Set(targets.map((target) => target.skuId))];
  const generation = ++bomOverlayLoadGeneration;
  bomOverlayLoadedIdentity.value = null;
  const stillCurrent = () => generation === bomOverlayLoadGeneration
    && isLoadedIdentityCurrent(identity);

  if (!factoryId || uniqueSkuIds.length === 0) {
    bomOverlayAuxiliaryByProcess.value = {};
    bomOverlayPackagingByOutput.value = {};
    bomOverlayRecipeIdByProcess.value = {};
    bomOverlayProductIdByRecipe.value = {};
    bomDraftNotices.value = [];
    bomOverlayRecipeWritable.value = {};
    bomOverlaySeasoningWorkspaceByRecipe.value = {};
    bomUnpricedCountByProduct.value = {};
    bomOverlaySubstitutesByRecipe.value = {};
    bomOverlayRecipeIdByOutput.value = {};
    bomOverlayPackagingRawByOutput.value = {};
    bomOverlayLoadedIdentity.value = { ...identity };
    refreshBomOverlay();
    return;
  }

  try {
    // ⛔ 不能用 getCurrentByProduct: 它按后端契约只返回 ACTIVE+is_current, 而
    // 调料/包材写入只接受 DRAFT —— 格子照着生效版渲染再往生效版写, prod 实测恒 409。
    // 详见 bomEditableRecipe.ts。这里取全部版本自行择一, 保证「显示的」与「写入的」
    // 是同一条记录(否则编辑既有行时, 行 id 属于另一个版本)。
    // D-S2-11: 预览历史工艺版本时, 配方只能是钉在那个版本上的; 没有就明说没有, 不拿当前配方顶替。
    const historyWorkflowId = previewingVersion.value !== null ? (definition.value?.id ?? null) : null;
    let historyNotice = '';
    const recipeResponses = await Promise.all(uniqueSkuIds.map(async (skuId) => {
      if (previewingVersion.value !== null) {
        try {
          const pinned = historyWorkflowId == null
            ? null
            : await getRecipePinnedToWorkflow(factoryId, skuId, Number(historyWorkflowId));
          const recipe = pinned?.success ? (pinned.data ?? null) : null;
          if (!recipe) historyNotice ||= '历史版本不含配方快照';
          return { skuId, recipe, versions: recipe ? [recipe] : [] };
        } catch {
          historyNotice = '历史版本的配方读取失败，未显示配方';
          return { skuId, recipe: null, versions: [] };
        }
      }
      try {
        const response = await bomRecipeApi.getVersionsByProduct(factoryId, skuId);
        const versions = response?.success ? [...(response.data ?? [])] : [];
        if (options.preferredDraft?.productTypeId === skuId
          && !versions.some((version) => version.id === options.preferredDraft?.id)) {
          versions.unshift(options.preferredDraft);
        }
        return { skuId, recipe: pickEditableRecipe(versions), versions };
      } catch {
        const preferred = options.preferredDraft?.productTypeId === skuId
          ? options.preferredDraft
          : null;
        return { skuId, recipe: preferred, versions: preferred ? [preferred] : [] };
      }
    }));
    if (!stillCurrent()) return;
    bomHistoryNotice.value = previewingVersion.value !== null ? historyNotice : '';

    const packagingByOutput: Record<string, BomOverlayPackagingInput> = {};
    const recipeIdBySku: Record<string, string> = {};
    const recipeIdByOutput: Record<string, string> = {};
    const productIdByRecipe: Record<string, string> = {};
    const recipeWritableById: Record<string, boolean> = {};
    const packagingRawByOutput: Record<string, BomRecipeItemView[]> = {};
    // ⛔ 这两个必须声明在下面那个 forEach **之前**。
    // 2026-08-08 事故: `packagingBindingsByOutput` 原本声明在 auxiliaryByProcess 旁边
    // (即这个 forEach 之后), 而 forEach 里第 1 个包材赋值就引用它 —— const 的 TDZ
    // 让它抛 `ReferenceError: Cannot access ... before initialization`, 被本函数末尾的
    // catch 吞成一行 console.error。后果是**整个 BOM 浮层加载全灭**: 辅料/包材 cell 全空、
    // hydrate 从不执行, 于是「改克数产生新工艺版本」在真机上恒定是断的。
    // TypeScript 抓不到这一类: 引用写在闭包里, 编译器假定它延后执行, 不报 TS2448。
    // 闸见 __tests__/noUseBeforeDefine.spec.ts —— 它按源码顺序判, 与执行时机无关。
    const materialBindingsByProcess: Record<string, WorkflowMaterialBinding[]> = {};
    const packagingBindingsByOutput: Record<string, WorkflowPackagingBinding[]> = {};
    // must-fix #8: 联合生产标注要报"当前实际生效的是哪个产出的配方" —— 用产出名做人话
    // 标签(配方本身没有独立的展示名), 按 recipeId 建索引, 供下面 auxiliaryByProcess 用。
    const outputNameByRecipe: Record<string, string> = {};
    const draftNotices: DraftBomNotice[] = [];
    recipeResponses.forEach(({ skuId, recipe, versions }) => {
      if (!recipe?.id) return;
      const outputNodeForNotice = finishedNodes.find((node) => String(node.data.skuId) === skuId);
      const notice = buildDraftBomNotice(
        skuId,
        String(outputNodeForNotice?.data.name ?? '未命名产出'),
        versions,
      );
      if (notice) draftNotices.push(notice);
      recipeIdBySku[skuId] = recipe.id;
      recipeWritableById[recipe.id] = isWritableRecipe(recipe);
      // ensureDraft 要按产品建草稿, 所以得能从 recipeId 反查它归哪个产品。
      productIdByRecipe[recipe.id] = skuId;
      const outputNode = finishedNodes.find((node) => String(node.data.skuId) === skuId);
      outputNameByRecipe[recipe.id] = String(outputNode?.data.name ?? '未命名产出');
      // 禁止降级处理: 基本单位缺失时占位「未配」, 不能拼出 "0.05 个/undefined" 这种半成品字符串。
      const outputBaseUnit = String(outputNode?.data.baseUnit ?? workflowText('production.workflow_apply.unset_unit'));
      const packagingItems = (recipe.items || []).filter((item) => item.materialCategory === 'PACKAGING');
      const rows: PackagingCellRow[] = packagingItems.map((item) => ({
        id: String(item.id),
        materialName: item.materialName || workflowText('production.workflow_apply.unnamed_material'),
        dosageText: formatPackagingDosageText(item.standardQuantity, item.unit, outputBaseUnit),
        naturalHint: formatPackagingNaturalHint(
          item.standardQuantity,
          item.unit,
          outputBaseUnit,
          item.naturalQuantity,
          item.packagingPackageUnitSnapshot,
          item.packagingConversionFactorSnapshot,
        ),
        markers: markersForPackagingRow({
          substituteCount: item.substituteDetails?.length ?? 0,
          isOptional: item.isOptional === true,
          perPortion: item.perPortion === true,
          packagingSpecId: item.packagingSpecId ?? null,
          packagingSpecNameSnapshot: item.packagingSpecNameSnapshot ?? null,
        }),
      }));
      targets.filter((target) => target.skuId === skuId).forEach((target) => {
        packagingByOutput[target.nodeId] = { rows };
        recipeIdByOutput[target.nodeId] = recipe.id;
        // #Task1: 包材编辑弹窗的 row prop 需要完整原始行(materialTypeId/standardQuantity/
        // 替代关系等), 不是上面 rows 里那份只供展示用的 PackagingCellRow。
        packagingRawByOutput[target.nodeId] = packagingItems;
        // 2026-08-08: 包材的**权威数值**收下来, 稍后 hydrate 进终端产出节点。
        // 同 materialBindings: rows 里那份是展示串(dosageText), 数值已经丢了, 不能当数据。
        packagingBindingsByOutput[target.nodeId] = packagingItems
          .filter((item) => item.materialTypeId != null && item.materialTypeId !== ''
            && typeof item.standardQuantity === 'number')
          .map((item) => ({
            materialTypeId: String(item.materialTypeId),
            materialName: item.materialName || null,
            standardQuantity: item.standardQuantity as number,
            ...(item.unit ? { unit: item.unit } : {}),
          }));
      });
    });

    const uniqueRecipeIds = [...new Set(Object.values(recipeIdBySku))];
    const [workspaceResponses, substitutesResponses] = await Promise.all([
      Promise.all(uniqueRecipeIds.map(async (recipeId) => {
        try {
          return { recipeId, response: await bomSeasoningApi.getWorkspace(factoryId, recipeId) };
        } catch {
          return { recipeId, response: null };
        }
      })),
      Promise.all(uniqueRecipeIds.map(async (recipeId) => {
        try {
          return { recipeId, response: await bomRecipeApi.listSubstitutes(factoryId, recipeId) };
        } catch {
          return { recipeId, response: null };
        }
      })),
    ]);
    if (!stillCurrent()) return;

    const substitutesByRecipe: Record<string, BomItemSubstituteView[]> = {};
    substitutesResponses.forEach(({ recipeId, response }) => {
      substitutesByRecipe[recipeId] = response?.success && Array.isArray(response.data) ? response.data : [];
    });

    const auxiliaryByProcess: Record<string, BomOverlayAuxiliaryInput> = {};
    // materialBindingsByProcess / packagingBindingsByOutput 已提到上面那个 forEach 之前声明 ——
    // 别搬回来, 搬回来就是 TDZ (见上面的事故注释)。
    const recipeIdByProcess: Record<string, string> = {};
    const workspaceByRecipe: Record<string, SeasoningWorkspace> = {};
    const unpricedByProduct: Record<string, number> = {};
    // must-fix #8: 统计每个工序节点被多少份不同 recipe 引用到 —— 独立于下面的
    // "first recipe wins" 判重, 覆盖判重发生之后仍要继续数, 否则统计会在第一份就停。
    const recipeIdsByProcessNode: Record<string, Set<string>> = {};
    workspaceResponses.forEach(({ recipeId, response }) => {
      if (!response?.success || !response.data) return;
      workspaceByRecipe[recipeId] = response.data;
      // 2026-09-02: 无价可绑之后, 缺价必须有常驻可见入口 —— 行标 ¥? + 产品气泡计数; 判据只认后端 MISSING_PRICE
      const unpricedIds = missingPriceBindingIds(response.data.anomalies);
      if (unpricedIds.size > 0) {
        const productId = productIdByRecipe[recipeId] ?? response.data.productTypeId;
        if (productId) unpricedByProduct[productId] = (unpricedByProduct[productId] ?? 0) + unpricedIds.size;
      }
      const relations = substitutesByRecipe[recipeId] || [];
      response.data.processes.forEach((process) => {
        const nodeId = process.workflowProcessNodeId;
        (recipeIdsByProcessNode[nodeId] ??= new Set<string>()).add(recipeId);
        // 联合生产(多终端产出共享同批工序节点)时, 第一个覆盖该工序的 recipe 生效 ——
        // 简化: 不同 recipe 对同一工序理应配同一批辅料, 若确有分歧只展示/编辑先命中的那份。
        if (auxiliaryByProcess[nodeId]) return;
        recipeIdByProcess[nodeId] = recipeId;
        // 阶段 3: 把**权威字段**收下来, 稍后 hydrate 进工序节点的 data.materialBindings。
        // 上面 rows 里那份是展示用的(dosageText 已经拼成字符串, 丢了数值), 不能拿来当数据。
        materialBindingsByProcess[nodeId] = process.bindings
          .filter((binding) => binding.materialTypeId != null && binding.materialTypeId !== '')
          .map((binding) => ({
            materialTypeId: String(binding.materialTypeId),
            materialName: binding.name || binding.materialName || null,
            dosagePerKgG: binding.dosagePerKgG,
            ...(binding.subsequentPotRatio != null
              ? { subsequentPotRatio: binding.subsequentPotRatio }
              : {}),
            ...(binding.unit ? { unit: binding.unit } : {}),
          }));
        auxiliaryByProcess[nodeId] = {
          usageSupported: process.standardUsageSupported === true,
          rows: process.bindings.map((binding): AuxiliaryCellRow => ({
            id: String(binding.id),
            materialName: binding.name || binding.materialName || '未命名辅料',
            dosageText: formatAuxiliaryDosageText(binding.dosagePerKgG),
            markers: markersForAuxiliaryRow({
              missingPrice: unpricedIds.has(String(binding.id)),
              subsequentPotRatio: binding.subsequentPotRatio,
              countInSeasoning: binding.countInSeasoning,
              substituteCount: relations.filter((relation) =>
                relation.parentKind === 'SEASONING_ITEM' && relation.parentSeasoningItemId === binding.id).length,
              costScope: process.costScope ?? null,
            }),
          })),
        };
      });
    });
    // must-fix #8 (review ruling 3a): "first recipe wins" 本身保留(接受的取舍), 但不能让
    // 用户以为自己在编辑唯一配方 —— 被 >1 份 recipe 引用的工序, 把当前实际生效的产出名
    // 标出来, 交给 WorkflowAuxiliaryNode.vue 在 cell 副标题下方渲染一行提示。
    Object.keys(auxiliaryByProcess).forEach((nodeId) => {
      const sharedAcrossRecipes = (recipeIdsByProcessNode[nodeId]?.size ?? 0) > 1;
      if (!sharedAcrossRecipes) return;
      auxiliaryByProcess[nodeId] = {
        ...auxiliaryByProcess[nodeId],
        sharedAcrossRecipes: true,
        recipeOutputName: outputNameByRecipe[recipeIdByProcess[nodeId]] ?? null,
      };
    });

    if (!stillCurrent()) return;
    hydrateMaterialBindingsIntoDefinition(materialBindingsByProcess, packagingBindingsByOutput, options);
    bomOverlayPackagingByOutput.value = packagingByOutput;
    bomOverlayAuxiliaryByProcess.value = auxiliaryByProcess;
    bomOverlayRecipeWritable.value = recipeWritableById;
    bomOverlayProductIdByRecipe.value = productIdByRecipe;
    bomDraftNotices.value = draftNotices;
    bomOverlayRecipeIdByProcess.value = recipeIdByProcess;
    bomOverlaySeasoningWorkspaceByRecipe.value = workspaceByRecipe;
    bomUnpricedCountByProduct.value = unpricedByProduct;
    bomOverlaySubstitutesByRecipe.value = substitutesByRecipe;
    bomOverlayRecipeIdByOutput.value = recipeIdByOutput;
    bomOverlayPackagingRawByOutput.value = packagingRawByOutput;
    bomOverlayLoadedIdentity.value = { ...identity };
    refreshBomOverlay();
  } catch (error) {
    if (!stillCurrent()) return;
    console.error('[ProductProcessWorkflow] BOM overlay data loading failed (辅料/包材 cell 会显示为空态)', error);
  }
}

/**
 * 物料档案原始行 —— 三个弹窗共用的**未筛来源**, 一次请求缓存下来。
 *
 * 🔴 缓存的是**没筛过**的那份。谁要用谁自己按自己的口径筛 (bomOverlayMaterialSources.ts),
 * 不允许把已筛好的列表赋给另一个用途 —— 那正是副产下拉曾经全是包材的成因。
 */
type BomOverlayArchiveRow = BomOverlayMaterialRow & SeasoningMaterialOption & PackagingMaterialOption;

const bomOverlayMaterialArchive = ref<BomOverlayArchiveRow[] | null>(null);

/**
 * 身份切换时同步清空所有 BOM 浮层派生缓存，并推进 generation 让旧请求失效。
 * 这些 key 在不同产品间可能复用，不能依赖下一次 loader 最终成功来覆盖旧值。
 */
function invalidateBomOverlayCaches(): void {
  bomOverlayLoadGeneration += 1;
  clearAuxOwnerPicker();
  bomOverlayLoadedIdentity.value = null;
  bomOverlayAuxiliaryByProcess.value = {};
  bomOverlayPackagingByOutput.value = {};
  bomOverlayRecipeIdByProcess.value = {};
  bomOverlayRecipeWritable.value = {};
  bomOverlayProductIdByRecipe.value = {};
  bomDraftNotices.value = [];
  bomOverlaySeasoningWorkspaceByRecipe.value = {};
  bomUnpricedCountByProduct.value = {};
  bomOverlaySubstitutesByRecipe.value = {};
  bomOverlayRecipeIdByOutput.value = {};
  bomOverlayPackagingRawByOutput.value = {};
  bomOverlayMaterialArchive.value = null;
  bomOverlayMaterials.value = [];
  bomOverlayMaterialsLoaded.value = false;
  bomOverlayPackagingMaterials.value = [];
  bomOverlayPackagingMaterialsLoaded.value = false;
  byproductMaterialOptions.value = [];
  byproductMaterialsLoaded.value = false;
  byproductMarkCandidates.value = [];
}

async function loadBomOverlayMaterialArchive(): Promise<BomOverlayArchiveRow[] | null> {
  if (bomOverlayMaterialArchive.value) return bomOverlayMaterialArchive.value;
  const factoryId = props.factoryId;
  const productTypeId = props.productTypeId;
  const generation = bomOverlayLoadGeneration;
  if (!factoryId) return null;
  const response = await get<BomOverlayArchiveRow[]>(`/${factoryId}/raw-material-types/active`);
  if (generation !== bomOverlayLoadGeneration
    || factoryId !== props.factoryId || productTypeId !== props.productTypeId) return null;
  const rows = response.success && response.data ? response.data : [];
  bomOverlayMaterialArchive.value = rows;
  return rows;
}

/**
 * 副产可选物料(2026-08-07 阶段 2)。
 *
 * 🔴 这份列表不能用 `rawMaterialOptions` 代替 —— 那份被 `isRawMaterialOption` 按
 * 「材质大类 === 原料」筛过, 而副产**按定义筛不出来**: 鸡架的材质是原料、肥油是油脂,
 * 按材质怎么筛都不对。副产只看物料上的 `isByproduct` 标记, 与材质正交。
 * (同一份档案筛出来的两个列表, 类型相同 ≠ 口径相同 —— 见 bomOverlayMaterialSources.ts
 *  顶部记的 #2313 事故: 当时把包材列表直接赋给副产, 编译全绿而功能上线即不可用。)
 *
 * 为什么是物料而不是产品 SKU: `bom_recipe_items.material_type_id` 是指向
 * `raw_material_types(id)` 的硬外键, 报工时 ByproductBatchMaterializer 也是按
 * materialTypeId 建 MaterialBatch。副产在系统里始终是**物料**。
 */
/**
 * 就地把某个原料标记为副产 —— 替掉「去『仓库 → 物料档案』勾一下」那条 dead-end。
 *
 * ⛔ 那条指引不只是把用户支走, 它当时**走不通**: updateMaterialType 漏了 setIsByproduct,
 * 用户照做勾完回来, 下拉还是空的 (后端已在同 PR 修)。既然这一步只是给一个物料打个标记,
 * 就该在画布上完成, 不必换页面。
 */
const byproductMarkVisible = ref(false);
const byproductMarkNodeId = ref<string | null>(null);
const byproductMarkKeyword = ref('');
const byproductMarkSelectedId = ref<string | null>(null);
const byproductMarkSubmitting = ref(false);
/** 候选 = 全部原料档案(不含已经是副产的) —— 已经是副产的走上面那个正常下拉。 */
const byproductMarkCandidates = ref<ByproductMaterialOption[]>([]);

async function openByproductQuickMark(materialNodeId: string): Promise<void> {
  byproductMarkNodeId.value = materialNodeId;
  byproductMarkKeyword.value = '';
  byproductMarkSelectedId.value = null;
  byproductMarkVisible.value = true;
  try {
    const rows = await loadBomOverlayMaterialArchive();
    if (!rows) return;
    const already = new Set(byproductMaterialOptions.value.map((item) => item.id));
    byproductMarkCandidates.value = rows
      .filter((row) => !already.has(String(row.id)))
      .map((row) => ({
        id: String(row.id),
        name: row.name,
        code: row.code ?? null,
        unit: row.unit ?? null,
      }));
  } catch {
    ElMessage.error('物料档案加载失败');
  }
}

const byproductMarkFiltered = computed(() => {
  const keyword = byproductMarkKeyword.value.trim().toLowerCase();
  const list = byproductMarkCandidates.value;
  if (!keyword) return list.slice(0, 50);
  return list
    .filter((item) => `${item.code ?? ''} ${item.name}`.toLowerCase().includes(keyword))
    .slice(0, 50);
});

async function confirmByproductQuickMark(): Promise<void> {
  const materialTypeId = byproductMarkSelectedId.value;
  const nodeId = byproductMarkNodeId.value;
  if (!materialTypeId || !nodeId || byproductMarkSubmitting.value) return;
  byproductMarkSubmitting.value = true;
  try {
    // 🔴 2026-08-18: 这里原来是 `put('/raw-material-types/{id}', { isByproduct: true })`,
    // 注释写着「null-tolerant 更新: 后端其余字段判空不动」—— service 层确实是 null-tolerant,
    // 但控制器上的 `@Valid` **在进 service 之前**就跑完, 而 RawMaterialTypeDTO 的 name 带
    // `@NotBlank`。于是这个只发一个字段的请求恒定被 400「原材料名称不能为空」挡在门外,
    // 「标记并选入」点了必弹两条红错。service 里那套 null-tolerant 分支是**到不了的代码**。
    // 改走专门的窄接口: 它自带的契约就只有 isByproduct 一个字段。
    const res = await patch(`/${props.factoryId}/raw-material-types/${materialTypeId}/byproduct`, {
      isByproduct: true,
    });
    if (!res.success) throw new Error(res.message || '标记失败');
    // 标记完必须让候选重新加载, 否则刚标的那个还是选不到 —— 这正是旧路径的坑。
    byproductMaterialsLoaded.value = false;
    await ensureByproductMaterialOptions();
    selectByproductSku(nodeId, materialTypeId);
    byproductMarkVisible.value = false;
    ElMessage.success('已标记为副产并选入本 Cell');
  } catch (error) {
    ElMessage({
      message: error instanceof Error ? error.message : '标记失败',
      type: 'error',
      duration: 0,
      showClose: true,
    });
  } finally {
    byproductMarkSubmitting.value = false;
  }
}

async function ensureByproductMaterialOptions(): Promise<void> {
  if (byproductMaterialsLoaded.value) return;
  try {
    const rows = await loadBomOverlayMaterialArchive();
    if (!rows) return;
    byproductMaterialOptions.value = selectByproductMaterials(rows).map((row) => ({
      id: String(row.id),
      name: row.name,
      code: row.code ?? null,
      unit: row.unit ?? null,
    }));
    byproductMaterialsLoaded.value = true;
  } catch {
    ElMessage.error('副产物料档案加载失败');
  }
}

async function ensureBomOverlayMaterials(): Promise<void> {
  if (bomOverlayMaterialsLoaded.value) return;
  const identity = currentLoadedIdentity();
  if (!identity || !isBomOverlayIdentityCurrent(identity)) return;
  try {
    const rows = await loadBomOverlayMaterialArchive();
    if (!rows || !isBomOverlayIdentityCurrent(identity)) return;
    bomOverlayMaterials.value = selectAuxiliaryMaterials(rows);
    bomOverlayMaterialsLoaded.value = true;
  } catch {
    ElMessage.error('辅料档案加载失败');
  }
}

// -- 联产图上「这份辅料算在哪个成品头上」的选择器(2026-09-01) --------------
const auxOwnerPickerVisible = ref(false);
const auxOwnerPickerProcessId = ref<string | null>(null);
const auxOwnerPickerRowId = ref<string | null>(null);
const auxOwnerPickerCandidates = ref<string[]>([]);
const auxOwnerPickerChoice = ref<string>('');
const auxOwnerPickerIdentity = ref<WorkflowIdentity | null>(null);

function clearAuxOwnerPicker(): void {
  auxOwnerPickerVisible.value = false;
  auxOwnerPickerIdentity.value = null;
  auxOwnerPickerProcessId.value = null;
  auxOwnerPickerRowId.value = null;
  auxOwnerPickerCandidates.value = [];
  auxOwnerPickerChoice.value = '';
}

function takeAuxOwnerSelection() {
  const processNodeId = auxOwnerPickerProcessId.value;
  const chosen = auxOwnerPickerChoice.value;
  const rowId = auxOwnerPickerRowId.value;
  const identity = auxOwnerPickerIdentity.value;
  const valid = identity && isBomOverlayIdentityCurrent(identity)
    && auxOwnerPickerCandidates.value.includes(chosen);
  clearAuxOwnerPicker();
  return valid && processNodeId && chosen ? { processNodeId, rowId, chosen } : null;
}

/** 选完成品继续原来的流程 —— ⛔ 不复制第二份打开逻辑。 */
async function confirmAuxOwner(): Promise<void> {
  const selection = takeAuxOwnerSelection();
  if (!selection) return;
  await openAuxiliaryEditor(selection.processNodeId, selection.rowId ?? undefined, selection.chosen);
}

// 辅料编辑入口 —— 直接复用既有 SeasoningBindingDialog(不新建编辑面, 见 task-6-brief.md)。
async function openAuxiliaryEditor(
  processNodeId: string, rowId?: string, forcedProductTypeId?: string,
): Promise<void> {
  // ⛔ fool-proof Rule 5(死胡同必须变成导航或解释): 「详情」按钮在只读态下始终渲染
  // (WorkflowAuxiliaryNode.vue 没有 v-if="canWrite" 挡它 —— 辅料行本身对只读用户也该
  // 可见), 过去这里直接静默 return, 用户点了没有任何反馈。SeasoningBindingDialog 是
  // 纯编辑表单、没有只读展示态(重写它不在本轮范围内), 所以这里不能替只读用户打开它;
  // 能做、且必须做的, 是把"什么都不做"换成一句解释。
  if (!canEdit.value) {
    ElMessage.info('当前无编辑权限，无法打开辅料编辑弹窗。Cell 上显示的是用量与标记，备注、单价、替代物料明细需有权限后在弹窗内查看。');
    return;
  }
  const accessGeneration = writeAccessGeneration;
  const identity = currentLoadedIdentity();
  if (!identity || !isCurrentBomWriteAccess(identity, accessGeneration)) return;
  // ⛔ 这里不能因为「没有 recipe」就早退: 该产品可能一条 BOM 版本都没有(冷启动),
  // 那不是「数据没加载完」而是「还没建过」—— 早退会让画布在这种最常见的起点上死掉,
  // 且提示词还是错的。归属产品能定就交给 resolveWritableRecipeId 去 ensureDraft。
  const recipeId = bomOverlayRecipeIdByProcess.value[processNodeId];
  await ensureBomOverlayMaterials();
  if (!isCurrentBomWriteAccess(identity, accessGeneration)) return;

  let auxProductTypeId = forcedProductTypeId || resolveProductForProcess(processNodeId);
  if (!auxProductTypeId) {
    // 🔴 2026-09-01 owner 实测:「包材跟辅料都没有办法去添加, 知道去哪儿加呀?
    //    不就是在这个[画布上加]吗?」—— 他说得对。
    //
    // 旧行为: 归属产品定不出来就弹一句「请先从产出侧的包材 cell 建立 BOM」然后 return。
    // 而归属定不出来的**唯一常见原因**是这张图产出了多个成品(联产/多线路) ——
    // `pickOwningProductId` 要求「画布上恰好一个成品」。于是任何联产图上辅料都加不了,
    // 而那句提示把用户支去另一扇门(实测在成品不是终端的图上那扇门也开不了) ⇒ 死循环。
    //
    // ⇒ 定不出来不该拒绝, 该**问用户算在哪个成品头上**。
    // ⚠️ 候选只取「从这道工序沿出边走得到的终端成品」, ⛔ 不是整张画布的成品 ——
    //    别的线路的成品选了就是错的归属。
    const candidates = downstreamFinishedSkuIds(flowNodes.value, flowEdges.value, processNodeId);
    if (candidates.length > 1) {
      auxOwnerPickerProcessId.value = processNodeId;
      auxOwnerPickerRowId.value = rowId ?? null;
      auxOwnerPickerCandidates.value = candidates;
      auxOwnerPickerChoice.value = candidates[0];
      auxOwnerPickerIdentity.value = { ...identity };
      auxOwnerPickerVisible.value = true;
      return;
    }
    if (candidates.length === 1) {
      auxProductTypeId = candidates[0];
    } else {
      // 真的一个成品都走不到 —— 这时那句「去建 BOM」才是**成立**的下一步。
      ElMessage.warning('这道工序往下走不到任何成品 Cell，无法确定辅料算在哪个成品的 BOM 上；请先把它接到成品线上');
      return;
    }
  }
  const writableRecipeId = await resolveWritableRecipeId(
    auxProductTypeId,
    recipeId,
    () => bomOverlayRecipeIdByProcess.value[processNodeId],
  );
  if (!writableRecipeId) return;
  if (!isCurrentBomWriteAccess(identity, accessGeneration)) return;
  // 重载后 workspace/process/binding 都要按草稿版重新取, 旧对象里的行 id 属于别的版本。
  const writableWorkspace = bomOverlaySeasoningWorkspaceByRecipe.value[writableRecipeId];
  const writableProcess = writableWorkspace?.processes
    .find((candidate) => candidate.workflowProcessNodeId === processNodeId) ?? null;
  if (!writableWorkspace || !writableProcess) {
    // 🔴 2026-08-10: 这里以前说「辅料数据尚未加载完成，请稍后重试」—— 那是编的。
    // 走到这一行时草稿刚刚 ensure 成功、workspace 也已重载, "没加载完"不成立,
    // 用户按提示重试一百次也是同一个结果。真实条件是**这道工序不在该配方的工序清单里**
    // (联合生产走到别的产出 / 画布工序与已生效 BOM 的工序目录不符), 说清楚才有下一步。
    ElMessage.warning(
      writableWorkspace
        ? '该工序不在当前 BOM 草稿的工序清单里，通常是画布工序与已生效 BOM 的工序目录不一致。请先保存画布草稿，让 BOM 跟着当前工艺重新对齐。'
        : '该产品的 BOM 草稿尚未就绪，请先保存画布草稿再配置辅料。',
    );
    return;
  }

  const binding = rowId
    ? (writableProcess.bindings.find((binding) => String(binding.id) === rowId) ?? null)
    : null;
  const relations = seasoningSubstituteRelations(bomOverlaySubstitutesByRecipe.value[writableRecipeId] || [], binding);
  showAuxiliaryEditor(props.factoryId, writableRecipeId, writableWorkspace.seasoningRevision, writableProcess, binding, relations);
}

function onAuxDialogSaved(): void {
  // 用户改了辅料克数/锅序 —— 这是对工艺定义的真实改动, 必须让图变 dirty,
  // 保存后才会产生新工艺版本(方案 B 的核心)。
  void loadBomOverlayData({ afterUserEdit: true });
}

// #Task1(2026-08-05 bom-canvas-phase3-2): 复用同一个 raw-material-types/active 端点,
// 只是过滤条件从 ensureBomOverlayMaterials 的"辅料/调料"换成"包材"分类 —— 不是新端点。
async function ensureBomOverlayPackagingMaterials(): Promise<void> {
  if (bomOverlayPackagingMaterialsLoaded.value) return;
  const identity = currentLoadedIdentity();
  if (!identity || !isBomOverlayIdentityCurrent(identity)) return;
  try {
    const rows = await loadBomOverlayMaterialArchive();
    if (!rows || !isBomOverlayIdentityCurrent(identity)) return;
    bomOverlayPackagingMaterials.value = selectPackagingMaterials(rows);
    bomOverlayPackagingMaterialsLoaded.value = true;
  } catch {
    ElMessage.error('包材档案加载失败');
  }
}

// 包材编辑入口 —— 画布上直接挂 PackagingBindingDialog(不再打开 BOM 抽屉, 见
// task-1-brief.md「拆抽屉之前必须先有它」); rowId 现在真正定位到那一行, 补上
// Phase 3-1 遗留的 should-fix(点某一行只能开抽屉页签, 跳不到该行)。
async function openPackagingEditor(outputNodeId: string, rowId?: string): Promise<void> {
  if (!canEdit.value) {
    ElMessage.info('当前无编辑权限，无法打开包材编辑弹窗。Cell 上显示的是用量与标记，备注、单价、替代物料明细需有权限后在弹窗内查看。');
    return;
  }
  const accessGeneration = writeAccessGeneration;
  const identity = currentLoadedIdentity();
  if (!identity || !isCurrentBomWriteAccess(identity, accessGeneration)) return;
  const node = flowNodes.value.find((candidate) => candidate.id === outputNodeId);
  if (node?.data?.kind !== 'FINISHED_GOOD' || !node.data?.skuId) {
    ElMessage.warning('包材数据尚未加载完成，请稍后重试');
    return;
  }
  // 同辅料: 零版本(冷启动)不早退, 交给 ensureDraft 建首版草稿。
  const recipeId = bomOverlayRecipeIdByOutput.value[outputNodeId];
  const row = rowId
    ? bomOverlayPackagingRawByOutput.value[outputNodeId]?.find((item) => String(item.id) === rowId) ?? null
    : null;
  if (rowId && !row) {
    ElMessage.warning('未找到对应的包材行，请刷新后重试');
    return;
  }
  await ensureBomOverlayPackagingMaterials();
  if (!isCurrentBomWriteAccess(identity, accessGeneration)) return;

  // 与辅料同因: 包材 item 也只能写进 DRAFT, 生效版返回「只有 DRAFT 状态可加 item」。
  const packProductTypeId = String(node.data.skuId ?? '') || bomOverlayProductIdByRecipe.value[recipeId];
  if (!packProductTypeId) {
    ElMessage.warning('未能确定该产出对应的成品，请刷新后重试');
    return;
  }
  const writablePackRecipeId = await resolveWritableRecipeId(
    packProductTypeId,
    recipeId,
    () => bomOverlayRecipeIdByOutput.value[outputNodeId],
  );
  if (!writablePackRecipeId) return;
  if (!isCurrentBomWriteAccess(identity, accessGeneration)) return;
  // 编辑既有行时, 行 id 必须来自草稿版 —— 生效版那份的 id 在草稿里不存在。
  const writableRow = rowId
    ? bomOverlayPackagingRawByOutput.value[outputNodeId]?.find((item) => String(item.id) === rowId) ?? null
    : null;
  if (rowId && !writableRow) {
    ElMessage.warning('该包材行在草稿版本中不存在，请刷新后重试');
    return;
  }

  packagingDialogFactoryId.value = props.factoryId;
  packagingDialogRecipeId.value = writablePackRecipeId;
  packagingDialogOutputName.value = String(node.data.name ?? '未命名产出');
  packagingDialogProductTypeId.value = String(node.data.skuId ?? '');
  // 禁止降级处理: 基本单位缺失时占位「未配」, 不能让弹窗拼出 "个/undefined" 这种半成品字符串。
  packagingDialogBaseUnit.value = String(node.data.baseUnit ?? '未配');
  packagingDialogRow.value = writableRow;
  packagingDialogVisible.value = true;
}

function onPackagingDialogSaved(): void {
  // 同 onAuxDialogSaved: 包材用量也是工艺定义的一部分, 改了要能保存成新版本。
  // (包材用量目前仍只落 BOM 表, 但 hydration 一旦覆盖到它, 这里就已经接对了。)
  void loadBomOverlayData({ afterUserEdit: true });
}

// -- 只读 BOM 明细抽屉 (2026-09-09) -----------------------------------------
//
// 🔴 为什么要有它: 点辅料/包材行以前**直接是写入口**, 于是只读用户被 `canWrite &&`
//    在子组件里挡掉 —— 挡住的同时也把「看一眼这行配了什么」一起挡掉了, 那是死胡同
//    (fool-proof Rule 5)。现在行点击一律先到这个**只读**抽屉; 「进入编辑」是抽屉里
//    的一个显式动作, 且只有 canEdit 才渲染。
//
// ⛔ openBomDetail 里**不允许**出现 openAuxiliaryEditor / openPackagingEditor 的调用 ——
//    那等于把只读入口重新接回写入口, 正是本次改动要根除的越权形状。守它的是
//    bomReadonlyDetail.behavior.spec.ts 里 canWrite=false 的整条路径断言(不是源码正则)。
type BomDetailKind = 'auxiliary' | 'packaging';

interface BomDetailRowView {
  id: string;
  materialName: string;
  /** 已折算的用量表达; 缺失时由 openBomDetail 填明确占位, ⛔ 不显示 0 或空白。 */
  dosageText: string;
  /** 折算前的原始表达(包材才有), 没有就是 null —— ⛔ 不要退化成空串当 title。 */
  naturalHint: string | null;
  markers: BomRowMarker[];
}

interface BomDetailContext {
  identity: WorkflowIdentity;
  kind: BomDetailKind;
  /** 辅料是 PROCESS 节点 id, 包材是 FINISHED_GOOD 节点 id —— 与写入口的入参同一个东西。 */
  ownerNodeId: string;
  /** 用户点的是哪一行(点「详情」按钮进来时为 null, 表示整张 cell)。 */
  rowId: string | null;
  title: string;
  subtitle: string;
  rows: BomDetailRowView[];
}

const bomDetailVisible = ref(false);
const bomDetailContext = ref<BomDetailContext | null>(null);
const bomDetailPanelRef = ref<HTMLElement | null>(null);
const bomDetailDialogRef = ref<HTMLDialogElement | null>(null);
let bomDetailTriggerElement: HTMLElement | null = null;

/**
 * 只读打开 BOM 明细。**纯读**: 只从已经派生好的浮层节点 data 里取(与 cell 上渲染的
 * 是同一份, 不另建第二份口径 —— 形态 D), 不发请求、不 ensureDraft、不开任何编辑面。
 */
function openBomDetail(kind: BomDetailKind, ownerNodeId: string, rowId?: string): void {
  const identity = currentLoadedIdentity();
  if (!identity || !isBomOverlayIdentityCurrent(identity)) {
    ElMessage.warning(workflowText('production.workflow_apply.detail_loading'));
    return;
  }
  const overlayId = `${BOM_OVERLAY_PREFIX}${kind === 'auxiliary' ? 'aux' : 'pack'}:${ownerNodeId}`;
  const node = flowNodes.value.find((candidate) => candidate.id === overlayId);
  if (!node) {
    // 禁止降级处理: 拿不到浮层节点就说拿不到, 不要开一个空抽屉冒充「没配」。
    ElMessage.warning(workflowText('production.workflow_apply.detail_unavailable'));
    return;
  }
  const activeElement = document.activeElement instanceof HTMLElement
    && document.activeElement.closest(`[data-id="${overlayId}"]`)
    ? document.activeElement
    : null;
  bomDetailTriggerElement = activeElement;
  if (kind === 'auxiliary') {
    const data = node.data as unknown as AuxiliaryCellData;
    bomDetailContext.value = {
      identity,
      kind,
      ownerNodeId,
      rowId: rowId ?? null,
      title: workflowText('production.workflow_apply.auxiliary_title', { name: data.processName }),
      subtitle: data.rows.length > 0
        ? workflowText('production.workflow_apply.auxiliary_subtitle', { count: data.rows.length })
        : workflowText('production.workflow_apply.auxiliary_empty'),
      rows: data.rows.map((row): BomDetailRowView => ({
        id: row.id,
        materialName: row.materialName,
        dosageText: row.dosageText && row.dosageText.trim() ? row.dosageText : workflowText('production.workflow_apply.missing_dosage'),
        // 辅料没有「折算前的原始表达」这一维(那是包材的 naturalHint) —— 恒 null。
        naturalHint: null,
        markers: row.markers,
      })),
    };
  } else {
    const data = node.data as unknown as PackagingCellData;
    bomDetailContext.value = {
      identity,
      kind,
      ownerNodeId,
      rowId: rowId ?? null,
      title: workflowText('production.workflow_apply.packaging_title', { name: data.outputName }),
      subtitle: data.rows.length > 0
        ? workflowText('production.workflow_apply.packaging_subtitle', { count: data.rows.length, unit: data.baseUnit })
        : workflowText('production.workflow_apply.packaging_empty'),
      rows: data.rows.map((row) => ({
        id: row.id,
        materialName: row.materialName,
        dosageText: row.dosageText && row.dosageText.trim() ? row.dosageText : workflowText('production.workflow_apply.missing_dosage'),
        naturalHint: row.naturalHint && row.naturalHint.trim() ? row.naturalHint : null,
        markers: row.markers,
      })),
    };
  }
  bomDetailVisible.value = true;
  void nextTick(() => {
    bomDetailDialogRef.value?.showModal();
    bomDetailPanelRef.value?.focus();
  });
}

function closeBomDetail(restoreFocus = true): void {
  bomDetailVisible.value = false;
  bomDetailContext.value = null;
  const trigger = bomDetailTriggerElement;
  bomDetailTriggerElement = null;
  if (restoreFocus) {
    void nextTick(() => {
      if (trigger?.isConnected) trigger.focus();
    });
  }
}

function onBomDetailKeydown(event: KeyboardEvent): void {
  if (!bomDetailVisible.value) return;
  if (event.key === 'Escape' || event.key === 'Delete' || event.key === 'Backspace') {
    event.preventDefault();
    event.stopImmediatePropagation();
    if (event.key === 'Escape') closeBomDetail();
    return;
  }
  if (event.key !== 'Tab') return;
  event.preventDefault();
  event.stopPropagation();
  const panel = bomDetailPanelRef.value;
  if (!panel) return;
  const focusable = Array.from(panel.querySelectorAll<HTMLElement>(
    'button:not([disabled]), [href], input:not([disabled]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])',
  ));
  if (focusable.length === 0) {
    panel.focus();
    return;
  }
  const currentIndex = focusable.indexOf(document.activeElement as HTMLElement);
  const nextIndex = event.shiftKey
    ? (currentIndex <= 0 ? focusable.length - 1 : currentIndex - 1)
    : (currentIndex < 0 || currentIndex === focusable.length - 1 ? 0 : currentIndex + 1);
  focusable[nextIndex]?.focus();
}

function keepBomDetailFocus(event: FocusEvent): void {
  const panel = bomDetailPanelRef.value;
  if (bomDetailVisible.value && panel && !panel.contains(event.target as globalThis.Node | null)) {
    panel.focus();
  }
}
onMounted(() => {
  window.addEventListener('keydown', onBomDetailKeydown, true);
  document.addEventListener('focusin', keepBomDetailFocus);
});
onUnmounted(() => {
  window.removeEventListener('keydown', onBomDetailKeydown, true);
  document.removeEventListener('focusin', keepBomDetailFocus);
});

/**
 * 抽屉里「进入编辑」—— 这是**唯一**从只读详情通往写入口的那条边, 因此权限判据写在这里,
 * 且写入口自己(openAuxiliaryEditor / openPackagingEditor)第一行的 canEdit 闸原样保留:
 * 两道闸都要, 少一道就变成「只剩一道就恒真」。
 */
async function beginEditingBomDetail(): Promise<void> {
  const context = bomDetailContext.value;
  if (!context) return;
  const identity = currentLoadedIdentity();
  if (!identity || !isBomOverlayIdentityCurrent(identity)
    || !isBomOverlayIdentityCurrent(context.identity)
    || !identitiesMatch(identity, context.identity)) {
    closeBomDetail(false);
    ElMessage.info('画布已切换产品，旧 BOM 明细已失效，请从当前产品重新打开');
    return;
  }
  if (!canEdit.value) {
    ElMessage.info('当前无编辑权限，只能查看 BOM 明细。');
    return;
  }
  const overlayId = `${BOM_OVERLAY_PREFIX}${context.kind === 'auxiliary' ? 'aux' : 'pack'}:${context.ownerNodeId}`;
  const node = flowNodes.value.find((candidate) => candidate.id === overlayId);
  if (!node) {
    closeBomDetail(false);
    ElMessage.warning('未找到当前产品的 BOM 明细 Cell，请刷新后重试');
    return;
  }
  const rows = (node.data as { rows?: Array<{ id: string }> }).rows;
  if (context.rowId && (!Array.isArray(rows) || !rows.some((row) => String(row.id) === context.rowId))) {
    closeBomDetail(false);
    ElMessage.warning('该 BOM 行已随版本更新失效，请刷新后重试');
    return;
  }
  bomDetailVisible.value = false;
  bomDetailContext.value = null;
  if (context.kind === 'auxiliary') {
    await openAuxiliaryEditor(context.ownerNodeId, context.rowId ?? undefined);
  } else {
    await openPackagingEditor(context.ownerNodeId, context.rowId ?? undefined);
  }
}

function propsMatchIdentity(identity: WorkflowIdentity): boolean {
  return props.factoryId === identity.factoryId
    && props.productTypeId === identity.productTypeId;
}

function activationMatchesIdentity(
  candidate: ProductProcessWorkflowActivation,
  identity: WorkflowIdentity,
): boolean {
  return candidate.factoryId === identity.factoryId
    && candidate.productTypeId === identity.productTypeId;
}

function isCurrentBomWriteAccess(identity: WorkflowIdentity, generation: number): boolean {
  return canEdit.value && generation === writeAccessGeneration && isBomOverlayIdentityCurrent(identity);
}

function currentLoadedIdentity(): WorkflowIdentity | null {
  const identity = loadedDefinitionIdentity.value;
  if (!identity
    || identity.factoryId !== props.factoryId
    || identity.productTypeId !== props.productTypeId) {
    return null;
  }
  return { ...identity };
}

function isLoadedIdentityCurrent(identity: WorkflowIdentity): boolean {
  return loadedDefinitionIdentity.value?.factoryId === identity.factoryId
    && loadedDefinitionIdentity.value?.productTypeId === identity.productTypeId
    && props.factoryId === identity.factoryId
    && props.productTypeId === identity.productTypeId;
}

function isBomOverlayIdentityCurrent(identity: WorkflowIdentity): boolean {
  return isLoadedIdentityCurrent(identity)
    && bomOverlayLoadedIdentity.value?.factoryId === identity.factoryId
    && bomOverlayLoadedIdentity.value?.productTypeId === identity.productTypeId;
}

/**
 * ⛔ 重新派生 BOM 浮层(辅料/包材 cell) —— 结构性挂在 hydrate() 内部, 不是散落
 * 在各个调用点各补一次。undo() / handleAutoLayout() / reconcileLoadedUnits() 等
 * 全部经由 hydrate() 整体替换 flowNodes/flowEdges, 若浮层派生只在"加载首次"那
 * 一个点做, 这些消费方会把浮层一并清空(见 task-6-brief.md Step 1b 的事故记录)。
 * 把派生做成 hydrate 的必经步骤, 「hydrate 之后浮层一定在」就是结构性保证,
 * 不依赖调用方记得再调一次。
 */
function refreshBomOverlay(): void {
  // BOM 数据重载、普通节点编辑和自动布局都会重新派生浮层。保留用户已经拖过的
  // 位置，避免 Cell 一刷新就跳回默认位置；位置只属于当前画布会话，不写入工艺定义。
  const existingOverlayPositions = new Map(
    flowNodes.value
      .filter(isBomOverlayNode)
      .map((node) => [node.id, { x: node.position.x, y: node.position.y }] as const),
  );
  const strippedNodes = stripBomOverlay(flowNodes.value);
  const strippedEdges = stripBomOverlayEdges(flowEdges.value);
  const workflowNodes: BomOverlaySourceNode[] = strippedNodes.map((node) => ({
    id: node.id,
    kind: (node.data as { kind: ProductProcessNodeKind }).kind,
    position: { x: node.position.x, y: node.position.y },
    data: node.data as BomOverlaySourceNodeData,
  }));
  // 辅料 Cell 放在工序上方, 决定留白的是**辅料自己的高度**(它要列辅料行, 本身就高),
  // 不是工序的高度 —— 工序往下长, 多高都不影响上方。上一版拿错了这个, 工序越高辅料被
  // 推得越远 (Steve 实测「辅料也是废了好远」)。这里量的是**上一帧已渲染的辅料浮层节点**。
  // ⛔ findNode 要判存在再调 —— 它是 useVueFlow 的可选成员, 直接调会在没提供它的宿主
  //    (含单测 mock) 上抛 TypeError, 把整个 definition 加载带挂 (74 条测试当场红)。
  const nodeHeights: Record<string, number> = {};
  flowNodes.value.filter(isBomOverlayNode).forEach((node) => {
    const measured = typeof findNode === 'function' ? findNode(node.id)?.dimensions?.height : undefined;
    if (typeof measured === 'number' && measured > 0) nodeHeights[node.id] = measured;
  });
  const { nodes: overlayNodes, edges: overlayEdges } = deriveBomOverlay({
    workflowNodes,
    auxiliaryByProcess: bomOverlayAuxiliaryByProcess.value,
    packagingByOutput: bomOverlayPackagingByOutput.value,
    nodeHeights,
  });
  flowNodes.value = [
    ...strippedNodes,
    // 浮层业务数据仍是只读投影：不可选、不可删；但位置是画布布局，允许拖动。
    // onNodeDragStop 对浮层单独处理，不会制造 Workflow dirty 或新版本。
    // 融合: 位置**恒等于 owner 的位置**, 视觉偏移全部交给 CSS(见 workflowFusedGroups.ts)。
    // ⛔ draggable:false —— 附属卡片不可独立拖动、不参与自由布局, 这是「融合」的定义之一;
    //    也因此 existingOverlayPositions 那份"用户拖过的位置"不再适用(附属没有自己的位置了)。
    ...overlayNodes.map((node) => ({
      id: node.id,
      type: node.type,
      position: node.position,
      data: node.data,
      draggable: false,
      selectable: false,
      deletable: false,
    })),
  ];
  flowEdges.value = [
    ...strippedEdges,
    ...overlayEdges.map((edge) => ({
      id: edge.id,
      source: edge.source,
      sourceHandle: edge.sourceHandle,
      target: edge.target,
      targetHandle: edge.targetHandle,
      // 不设 type —— 与主流程边一样走 vue-flow 默认曲线, 见 bomOverlay.OVERLAY_EDGE_STYLE。
      style: edge.style,
      markerEnd: MarkerType.ArrowClosed,
      selectable: false,
      deletable: false,
      updatable: false,
      zIndex: 1,
      // 融合之后附属卡片与 owner 边框直接相接, 中间没有空隙可以画线 ——
      // 再渲染这条投影边就是交接明说的「悬挂线」。仍保留在数据里(归属判定与
      // isDerivedBomOverlayConnection 白名单继续复用它), 只是不显形。
      hidden: true,
    })),
  ];
  reconcileFusedPositions();
}

function hydrate(nextDefinition: ProductProcessWorkflowDefinition): boolean {
  definition.value = toPlainWorkflowValue(nextDefinition);
  flowNodes.value = nextDefinition.nodes.map((node) => ({
    id: node.id,
    type: node.kind === 'PROCESS' ? 'process' : 'material',
    position: { ...node.position },
    data: { ...toPlainWorkflowValue(node.data), kind: node.kind },
  }));
  flowEdges.value = nextDefinition.edges.map((edge) => ({
    ...edge,
    markerEnd: MarkerType.ArrowClosed,
    style: { stroke: '#1b65a8', strokeWidth: 2 },
  }));
  projectUniqueRawMaterialBindings();
  refreshPortMaterialMetadata();
  refreshBomOverlay();
  // 图里已经有副产 ⇒ 把副产物料池拉起来(下拉要用, 单位对账也要用)。
  // 这里不 await —— 渲染不必等它; 保存路径上有一次 await 的兜底。
  if (canvasHasByproduct()) void ensureByproductMaterialOptions();
  // 节点整体换了一批 ⇒ 旧的 focus id 可能一个都不在了。不清理就会「全部淡化」= 白屏(§9)。
  applyFocusClasses();
  return false;
}

/** 画布上有没有副产 Cell —— 决定要不要把副产物料池拉起来。 */
function canvasHasByproduct(): boolean {
  return flowNodes.value.some((node) => (node.data as MaterialNodeData)?.isByproduct === true);
}

function currentDefinition(): ProductProcessWorkflowDefinition {
  const base = definition.value || {
    schemaVersion: 1 as const,
    status: 'DRAFT' as const,
    version: 1,
    nodes: [],
    edges: [],
    viewport: { x: 0, y: 0, zoom: 1 },
  };
  const viewport = getViewport();
  return {
    ...toPlainWorkflowValue(base),
    status: base.status,
    // ⛔ 浮层节点(辅料/包材 cell)是 BOM 数据的投影, 不属于工艺定义。
    // 混进去会改 revision hash → 改一克盐就让所有 BOM 需要重新对齐。
    nodes: stripBomOverlay(flowNodes.value).map(serializeFlowNode),
    // ⛔ 浮层边(辅料 cell → 工序 / 产出 → 包材 cell 的投影连接)同样必须剥离,
    // 否则序列化出的定义会带着指向已被剥离节点的悬空引用发去后端。
    edges: stripBomOverlayEdges(flowEdges.value).map(serializeFlowEdge),
    viewport: { x: viewport.x, y: viewport.y, zoom: viewport.zoom },
  };
}

/**
 * 阶段 3(版本合一): 把投入明细从 BOM 表 hydrate 进工艺定义的工序节点。
 *
 * ## ⛔ 为什么这里【绝对不能】走 mutate()
 * mutate() 会置 dirty 并 bump editSeq —— 那意味着**用户只是打开一张图就变成"有未保存改动"**,
 * 保存后还会造出一个内容与旧版完全等价的新工艺版本。版本线会因为"看了一眼"而增长,
 * 这跟方案 B「改画布才产生新版本」正好相反。
 *
 * 所以这是一次**幂等的加载期投影**: 只在数值真的不同时才写, 写完不置 dirty。
 * 判据: 连开两次同一张图, `dirty` 必须仍是 false(见 materialBindingsHydration.spec.ts)。
 *
 * ## 为什么写在节点上而不是继续放浮层
 * 浮层是从 BOM 表派生的展示物, 不进 nodesJson 也就不进 revisionHash ——
 * 改克数因此不会产生新版本。方案 B 要的正好相反。
 */
function hydrateMaterialBindingsIntoDefinition(
  bindingsByProcess: Record<string, WorkflowMaterialBinding[]>,
  packagingByOutput: Record<string, WorkflowPackagingBinding[]>,
  options: { afterUserEdit?: boolean } = {},
): void {
  let changed = false;
  // 包材挂终端产出节点 —— 与辅料同一套 dirty 口径, 改了就该产生新工艺版本。
  flowNodes.value.forEach((node) => {
    if (node.type !== 'material') return;
    const next = packagingByOutput[node.id] ?? [];
    const data = node.data as MaterialNodeData;
    const current = Array.isArray(data.packagingBindings) ? data.packagingBindings : [];
    if (JSON.stringify(current) === JSON.stringify(next)) return;
    if (current.length === 0 && next.length === 0) return;
    data.packagingBindings = next;
    changed = true;
  });
  flowNodes.value.forEach((node) => {
    if (node.type !== 'process') return;
    const next = bindingsByProcess[node.id] ?? [];
    const data = node.data as ProcessNodeData;
    const current = Array.isArray(data.materialBindings) ? data.materialBindings : [];
    // 逐字比对(而不是"有就覆盖"): 相同就不写, 否则每次加载都在制造无意义的对象身份变化,
    // 而 vue 的响应式会把它当成真改动传播出去。
    if (JSON.stringify(current) === JSON.stringify(next)) return;
    if (current.length === 0 && next.length === 0) return;
    data.materialBindings = next;
    changed = true;
  });
  if (!changed) return;
  refreshBomOverlay();

  // 🔴 这两条分支是「改克数产生新工艺版本」的最后一环, 缺了它整条链就是断的:
  //    数据进了定义、revisionHash 也覆盖它 —— 但没人把图标记成 dirty,
  //    用户就永远不会被提示保存, 于是新版本永远不会产生。两头都对、中间断掉。
  //
  //  · 加载期(afterUserEdit=false): ⛔ 不置 dirty。否则打开一张图就变成
  //    「有未保存改动」, 版本线会因为「看了一眼」而增长。
  //  · 用户改完辅料/包材之后(afterUserEdit=true): 必须置 dirty —— 那是真实改动。
  if (options.afterUserEdit) {
    editSeq += 1;
    workflowBomSyncPreflight.value = null;
    dirty.value = true;
  }
}

function serializeFlowNode(node: Node): ProductProcessWorkflowNode {
  const clonedData = toPlainWorkflowValue(node.data || {}) as Record<string, unknown>;
  const kind = clonedData.kind as ProductProcessNodeKind;
  delete clonedData.kind;
  return {
    id: node.id,
    kind,
    position: snapPosition(node.position),
    data: clonedData as MaterialNodeData | ProcessNodeData,
  };
}

function serializeFlowEdge(edge: Edge): ProductProcessWorkflowEdge {
  return {
    id: edge.id,
    source: edge.source,
    sourceHandle: edge.sourceHandle || 'output',
    target: edge.target,
    targetHandle: edge.targetHandle || 'input',
  };
}

function remember(snapshot = currentDefinition()): void {
  history.value.push(toPlainWorkflowValue(snapshot));
  if (history.value.length > 50) history.value.shift();
}

function mutate(action: () => void): void {
  if (!canEdit.value) return;
  remember();
  action();
  projectUniqueRawMaterialBindings();
  refreshPortMaterialMetadata();
  // ⛔ must-fix #7: hydrate() 早就会重新派生浮层(#node-bomAuxiliary/#node-bomPackaging),
  // 但大多数图编辑(加工序/加端口/连线...)走的是 mutate() 直接改 flowNodes/flowEdges,
  // 不经过 hydrate()。不在这里补一次, 新加的工序/成品节点在下一次 hydrate(undo/自动布局/
  // 重新加载)之前完全没有辅料/包材 cell —— 跟 #3 是同一种"缺席被当成已配置"的混淆,
  // 只是发生在"节点刚创建, BOM 数据里压根还没有它"这个更早的时刻。refreshBomOverlay
  // 是幂等的纯派生(见其函数注释), 每次 mutate 都跑一次代价可接受。
  refreshBomOverlay();
  applyFocusClasses();
  editSeq += 1;
  workflowBomSyncPreflight.value = null;
  dirty.value = true;
  scheduleAutoSave();   // #11: 每次改动都重排防抖 (即使 dirty 已是 true, watch transition 不会触发)
}

function undo(): void {
  if (!canEdit.value) return;
  const previous = history.value.pop();
  if (!previous) return;
  // undo 之后节点集合整个换掉, 旧 focus id 可能全部失效 —— 先清, hydrate 里再对账一次(§9)。
  clearFocus();
  hydrate(previous);
  editSeq += 1;
  workflowBomSyncPreflight.value = null;
  dirty.value = true;
  scheduleAutoSave();
}

function onNodeClick({ node, event }: NodeMouseEvent): void {
  // ⛔ VueFlow 的 node.selectable=false 只挡它自己内部的选中逻辑, 不挡 @node-click 事件
  // 本身(它的 onSelectNode 无条件 emit.click)—— 这里若不早退, 下面几行会直接在
  // flowNodes.value 里手动把浮层节点的 .selected 置 true, 绕过 selectable 的保护。
  if (isBomOverlayNode(node)) return;
  closeCanvasDropdowns(event);
  selectedNodeId.value = node.id;
  acknowledgePublishBindingError(node.id);
  const ids = event?.ctrlKey || event?.metaKey ? new Set(selectedCellIds.value) : new Set<string>();
  ids.add(node.id);
  flowNodes.value = flowNodes.value.map((candidate) => ({
    ...candidate,
    selected: ids.has(candidate.id),
  }));
  selectEdgesConnectedTo(ids);
}

function onNodeDragStart({ node }: { node: Node }): void {
  if (!canEdit.value) return;
  if (isBomOverlayNode(node)) {
    // ⛔ 浮层 Cell(辅料/包材)是 selectable:false 的投影, 它不该带着当前选区一起走。
    //    不清选区的话: 选中过某个 Cell 再去拖包材, vue-flow 会把选区里的节点一并拖动
    //    (Steve 实测「移动包材 cell 副产 cell 也跟着移动了」)。
    // 用 vue-flow 的 API 清选区, 不直接摸 node.selected —— 那是 GraphNode 的运行时字段,
    // Node 类型上没有 (vue-tsc -b 会红; 本地 `-p tsconfig.json` 跑不出来, CI 用的是 -b)。
    if (typeof removeSelectedNodes === 'function') removeSelectedNodes(getSelectedNodes?.value ?? []);
    // 🔴 2026-08-12 (Steve 实测「拖包材 cell, 卤制猪蹄半成品 cell 会同步移动」):
    // 上面那句清选区**不足以**挡住联动 —— vue-flow 在 drag-start 触发【之前】就已经
    // 算好「这一拖要带哪些节点」, 这时候再清选区来不及。而 onNodeDragStop 的浮层分支
    // 会把 dragged 里【每一个】节点的位置都写回去, 等于把这次误拖【固化】下来。
    //
    // 所以这里记下真实节点的原位置, 停下时凡是被顺带拖走的一律还原 ——
    // 不依赖"清选区有没有赶上", 是结果层面的兜底。
    overlayDragOrigins = new Map(
      flowNodes.value
        .filter((candidate) => !isBomOverlayNode(candidate))
        .map((candidate) => [candidate.id, { x: candidate.position.x, y: candidate.position.y }]),
    );
    dragStartSnapshot.value = null;
    return;
  }
  overlayDragOrigins = null;
  dragStartSnapshot.value = currentDefinition();
}

/**
 * ⚠️ 必须消费 `nodes`(被拖动的**全部**节点), 不能只认 `node`。
 *
 * vue-flow 的多选拖动会同时移动选区里的所有节点, 但事件里的 `node` 只是「手抓着的那个」。
 * 只提交它 = 其余被拖动的节点位置**从未写回** → 下一次重绘它们弹回原处
 * (Steve 实测「拖动以后 cell 总是会自动布局到某个地方」)。
 * NodeDragEvent 本来就带 `nodes: GraphNode[]`, 我们一直没用。
 */
function onNodeDragStop({ node, nodes }: { node: Node; nodes?: Node[] }): void {
  if (!canEdit.value) return;
  const dragged = nodes && nodes.length ? nodes : [node];
  if (isBomOverlayNode(node)) {
    dragged.forEach((moved) => {
      const target = flowNodes.value.find((candidate) => candidate.id === moved.id);
      if (!target) return;
      if (isBomOverlayNode(moved)) {
        target.position = { x: moved.position.x, y: moved.position.y };
        return;
      }
      // 真实 Cell 被浮层这一拖顺带带走了 —— 还原, 不要把误拖写进工艺定义。
      // (拖浮层按设计不该产生 dirty/新版本, 所以这里也【不】置 dirty。)
      const origin = overlayDragOrigins?.get(moved.id);
      if (origin) target.position = { x: origin.x, y: origin.y };
    });
    overlayDragOrigins = null;
    dragStartSnapshot.value = null;
    return;
  }
  overlayDragOrigins = null;
  if (dragStartSnapshot.value) remember(dragStartSnapshot.value);
  dragStartSnapshot.value = null;
  dragged.forEach((moved) => {
    const target = flowNodes.value.find((candidate) => candidate.id === moved.id);
    if (!target) return;
    // 浮层节点不吃网格对齐(它是投影, 位置只属于画布会话); 真实节点才 snap。
    target.position = isBomOverlayNode(moved)
      ? { x: moved.position.x, y: moved.position.y }
      : snapPosition(moved.position);
  });
  // 拖 owner 之后整组跟上 —— 融合附属没有自己的位置, 它的位置就是 owner 的位置。
  reconcileFusedPositions();
  editSeq += 1;
  dirty.value = true;
  scheduleAutoSave();
}

/**
 * 拖动**过程中**让整组跟着走。只有这一句还不够(停下时还要 reconcile 一次),
 * 但没有它, 用户会看到附属卡片留在原地、直到松手才瞬移过去 —— 那正好是「能扯开」的观感。
 */
function onNodeDrag({ nodes }: { nodes?: Node[] }): void {
  if (!canEdit.value) return;
  if (!nodes || nodes.length === 0) return;
  const moved = new Map(nodes.map((node) => [node.id, node.position]));
  for (const attachment of fusedAttachments.value) {
    const ownerPosition = moved.get(attachment.ownerId);
    if (!ownerPosition) continue;
    const node = flowNodes.value.find((candidate) => candidate.id === attachment.id);
    if (node) node.position = { x: ownerPosition.x, y: ownerPosition.y };
  }
}

function onViewportChangeEnd(viewport: ViewportTransform): void {
  if (!definition.value || !canEdit.value || locatingCompleteness) return;
  definition.value.viewport = { x: viewport.x, y: viewport.y, zoom: viewport.zoom };
  editSeq += 1;
  dirty.value = true;
  scheduleAutoSave();
}

// ── 手动拖拽连线 (#8) ────────────────────────────────────────────────
// 拖线不是"加一条边"就完事——必须和「+来源/+产出」按钮产出一致的
// 端口↔物料模型 (process.ports 带 direction + materialNodeId, 边 anchor 到
// port.id), 否则序列化/hydrate/报工会错。物料→工序 = 新增 INPUT 端口 (合流);
// 工序→物料 = 新增 OUTPUT 端口 (产出)。均绑定"已存在"的物料 Cell, 不新建物料。

function nodeKind(node: Node | undefined): string {
  return String((node?.data as { kind?: string } | undefined)?.kind || '');
}

/** 校验一条待建连接是否合法 (Vue Flow 拖拽时实时调用, 非法则不允许落下)。
 *  类型规则委托给纯函数 evaluateWorkflowConnection (workflowModel, 已单测)。 */
function isValidConnection(connection: Connection): boolean {
  const source = flowNodes.value.find((n) => n.id === connection.source);
  const target = flowNodes.value.find((n) => n.id === connection.target);
  if (!source || !target) return false;
  // Vue Flow 也用这道门校验程序派生的 v-model edges。浮层节点没有工艺 kind，
  // 必须先按精确的节点归属 + handle 组合放行，否则三条派生边会被静默丢弃。
  if (isDerivedBomOverlayConnection(connection)) return true;
  if (isBomOverlayNode(source) || isBomOverlayNode(target)) return false;
  return evaluateWorkflowConnection(nodeKind(source), nodeKind(target), source.id === target.id).valid;
}

function attachInputBinding(process: Node, material: Node): boolean {
  const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
  if (data.ports.some((p) => p.direction === 'INPUT' && p.materialNodeId === material.id)) return false;
  const inputCount = data.ports.filter((p) => p.direction === 'INPUT').length;
  const portId = `input:${nextGraphIdSeed()}`;
  const materialData = material.data as { baseUnit?: string; kind?: Exclude<ProductProcessNodeKind, 'PROCESS'> };
  const unit = String(materialData?.baseUnit || data.inputUnit);
  // Keep the port's material kind in sync with the Cell.  This is especially
  // important for a defective/rework output connected back into a later
  // process: the edge alone is not enough for the persistence/runtime
  // validators to identify the input as a semi-finished material.
  data.ports = [...data.ports, {
    id: portId,
    direction: 'INPUT',
    materialNodeId: material.id,
    materialKind: materialData?.kind,
    unit,
    ordinal: inputCount,
  }];
  flowEdges.value.push(flowEdge(material.id, 'output', process.id, portId));
  return true;
}

function attachOutputBinding(process: Node, material: Node): boolean {
  const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
  if (data.ports.some((p) => p.direction === 'OUTPUT' && p.materialNodeId === material.id)) return false;
  const outputCount = data.ports.filter((p) => p.direction === 'OUTPUT').length;
  const portId = `output:${nextGraphIdSeed()}`;
  const materialKind = nodeKind(material) as Exclude<ProductProcessNodeKind, 'PROCESS'>;
  const unit = String((material.data as { baseUnit?: string })?.baseUnit || data.outputUnit);
  data.ports = [
    ...data.ports,
    { id: portId, direction: 'OUTPUT', materialNodeId: material.id, materialKind, unit, ordinal: outputCount },
  ];
  flowEdges.value.push(flowEdge(process.id, portId, material.id, 'input'));
  return true;
}

function onConnect(connection: Connection): void {
  if (!canEdit.value || !isValidConnection(connection)) return;
  const source = flowNodes.value.find((n) => n.id === connection.source);
  const target = flowNodes.value.find((n) => n.id === connection.target);
  if (!source || !target) return;
  const materialToProcess = nodeKind(source) !== 'PROCESS';
  const process = materialToProcess ? target : source;
  const material = materialToProcess ? source : target;
  // 先判重, 避免空 history 记录
  const dataPorts = (process.data as ProcessNodeData).ports;
  const dir = materialToProcess ? 'INPUT' : 'OUTPUT';
  if (dataPorts.some((p) => p.direction === dir && p.materialNodeId === material.id)) {
    ElMessage.info(materialToProcess ? '该物料已是本工序的投入' : '该物料已是本工序的产出');
    return;
  }
  let boundPortId = '';
  mutate(() => {
    if (materialToProcess) attachInputBinding(process, material);
    else attachOutputBinding(process, material);
    const ports = (process.data as ProcessNodeData).ports;
    boundPortId = ports[ports.length - 1]?.id || '';
  });
  connectionMadeThisDrag = true;
  pulseHandle(process.id, boundPortId);
}

let connectingFromNodeId = '';
let connectionMadeThisDrag = false;

function onConnectStart(params: { nodeId?: string | null } | undefined): void {
  const node = flowNodes.value.find((n) => n.id === params?.nodeId);
  connectingFromKind.value = nodeKind(node) === 'PROCESS' ? 'PROCESS' : node ? 'MATERIAL' : '';
  connectingFromNodeId = params?.nodeId || '';
  connectionMadeThisDrag = false;
}

// 8d: 从物料 Cell 拖到「空白画布」松手 = 想接着往下做 → 引导"增加后续工序"
// (复用现有 dialog, 用户仍要选工序, 不盲目创建)。保守触发:
//  - 只在真的落在空白 pane (不是落在某个 cell 上, 哪怕非法) 才触发;
//  - 只处理 物料→空白 这个"续链"手势; 工序→空白 不自动建 (风险高, 有 +产出按钮兜底)。
function onConnectEnd(event?: MouseEvent | TouchEvent): void {
  const fromKind = connectingFromKind.value;
  const fromId = connectingFromNodeId;
  const made = connectionMadeThisDrag;
  connectingFromKind.value = '';
  connectingFromNodeId = '';
  if (made || !canEdit.value || !fromId || fromKind !== 'MATERIAL') return;
  const target = event?.target as HTMLElement | null;
  if (target?.closest?.('.vue-flow__node')) return; // 落在 cell 上(非法目标) 不触发续链
  openAddProcess(fromId);
}

// ── 连错可删 ────────────────────────────────────────────────
function onEdgeClick({ edge, event }: EdgeMouseEvent): void {
  if (isBomOverlayEdge(edge)) return;
  closeCanvasDropdowns(event);
  flowNodes.value = flowNodes.value.map((node) => (
    isCanvasElementSelected(node) ? { ...node, selected: false } : node
  ));
  selectedNodeId.value = '';
  selectedEdgeId.value = edge.id;
  flowEdges.value = flowEdges.value.map((candidate) => ({
    ...candidate,
    selected: candidate.id === edge.id,
  }));
}

function selectEdgesConnectedTo(nodeIds: Set<string>): void {
  flowEdges.value = flowEdges.value.map((edge) => ({
    ...edge,
    selected: !isBomOverlayEdge(edge) && (nodeIds.has(edge.source) || nodeIds.has(edge.target)),
  }));
  selectedEdgeId.value = '';
}

async function onSelectionEnd(): Promise<void> {
  await nextTick();
  selectEdgesConnectedTo(new Set(selectedCellIds.value));
}

function clearEdgeSelection(): void {
  selectedEdgeId.value = '';
  flowEdges.value = flowEdges.value.map((edge) => (
    isCanvasElementSelected(edge) ? { ...edge, selected: false } : edge
  ));
}

function onPaneClick(): void {
  if (completenessTarget.value) {
    completenessTarget.value = null;
    applyFocusClasses();
  }
  closeCanvasDropdowns();
  selectedNodeId.value = '';
  clearEdgeSelection();
}

function closeCanvasDropdowns(event?: MouseEvent | TouchEvent): void {
  const target = event?.target;
  if (target instanceof Element && target.closest(
    '.workflow-sku-picker, .workflow-sku-picker-popper, .raw-selector, .raw-category-filter-shell',
  )) return;
  if (document.activeElement instanceof HTMLElement) document.activeElement.blur();
  window.dispatchEvent(new Event('workflow-close-dropdowns'));
}

/** 删除一条边, 并同步解绑对应的工序端口 (保持模型一致, 反向于 attach) */
/**
 * 🔴 2026-08-12 (Steve 提出): **每个工序 Cell 至少保留一个产出 Cell**。
 *
 * <p>业务口径: 建工序时产出 Cell 是跟着一起生成的(见 confirmAddProcess 的提示语
 * 「自动生成工序 Cell、产出 Cell 和两条连接」), 二者本就是绑定关系。工序没有产出
 * 在业务上不成立 —— 报工时无处可填产出 SKU 与数量。
 *
 * <p>但删除路径**没有守住这条**: 实测(单测探针)建完工序后删掉那个产出 Cell,
 * 工序原样留在画布上、`OUTPUT 端口 = []`。这种半截状态正是「产出物料区看着不对」
 * 一类问题的来源。
 *
 * <p>⚠️ 这条规则有**三个承载点**, 只堵一个另两个就是绕过口:
 * {@link removeNode}(单个删) / {@link removeSelectedElements}(框选批量删) /
 * {@link removeEdgeById}(删工序到产出 Cell 的那根线, 走 detachEdgePort)。
 * 所以判据收敛在这一个函数里, 三处都调它。
 *
 * @param removed 本次将要移除的东西
 * @return 会因此失去全部产出的工序名; 空数组表示可以放行
 */
function processesLosingLastOutput(removed: {
  materialIds?: ReadonlySet<string>;
  portIds?: ReadonlySet<string>;
  processIds?: ReadonlySet<string>;
}): string[] {
  const materialIds = removed.materialIds ?? new Set<string>();
  const portIds = removed.portIds ?? new Set<string>();
  const processIds = removed.processIds ?? new Set<string>();
  const losing: string[] = [];
  flowNodes.value.forEach((node) => {
    if (nodeKind(node) !== 'PROCESS') return;
    // 工序本身也被删 → 它有没有产出无所谓。
    if (processIds.has(node.id)) return;
    const data = node.data as ProcessNodeData;
    const outputs = data.ports.filter((port) => port.direction === 'OUTPUT');
    if (outputs.length === 0) return;   // 本来就没有(异常存量图), 不由这条规则负责修
    const surviving = outputs.filter((port) => (
      !portIds.has(port.id) && !materialIds.has(port.materialNodeId)
    ));
    if (surviving.length === 0) {
      losing.push(data.processName || '该工序');
    }
  });
  return losing;
}

/** 拦下会让工序失去全部产出的删除; 返回 true 表示已拦(调用方应直接 return)。 */
function blockedByLastOutputRule(removed: {
  materialIds?: ReadonlySet<string>;
  portIds?: ReadonlySet<string>;
  processIds?: ReadonlySet<string>;
}): boolean {
  const losing = processesLosingLastOutput(removed);
  if (losing.length === 0) return false;
  // ⛔ 出口必须是**能走通**的动作: 要么补一个产出, 要么连工序一起删。
  //    (不能像别处那样把用户指回他刚被拦下的那个动作。)
  ElMessageBox.alert(
    `工序「${losing.join('」「')}」将没有任何产出 Cell。`
    + '每道工序必须至少保留一个产出 —— 否则报工时无处填写本次产出的 SKU 与数量。\n\n'
    + '请改为：先用「+ 产出 Cell（分流）」补一个产出，再删这个；'
    + '或者直接删掉整个工序 Cell（产出会随它一起移除）。',
    '工序至少要有一个产出',
    { type: 'warning', confirmButtonText: '我知道了' },
  ).catch(() => { /* 关闭即可 */ });
  return true;
}

function detachEdgePort(edge: Edge): void {
  const processNode = flowNodes.value.find((node) => (
    nodeKind(node) === 'PROCESS' && (node.id === edge.source || node.id === edge.target)
  ));
  if (!processNode) return;
  const isOutput = processNode.id === edge.source;
  const portId = isOutput ? edge.sourceHandle : edge.targetHandle;
  const data = processNode.data as ProcessNodeData;
  data.ports = data.ports.filter((port) => port.id !== portId);
}

function removeEdgeById(edgeId: string): void {
  if (!canEdit.value) return;
  const edge = flowEdges.value.find((e) => e.id === edgeId);
  if (!edge) return;
  if (isBomOverlayEdge(edge)) return;
  // 承载点 3/3: 删掉「工序 → 产出 Cell」那根线, 也会经 detachEdgePort 摘掉产出端口。
  if (edge.sourceHandle && blockedByLastOutputRule({ portIds: new Set([edge.sourceHandle]) })) return;
  mutate(() => {
    // 找到该边连的工序端 + 端口 id (INPUT: 边的 targetHandle=portId; OUTPUT: sourceHandle=portId)
    detachEdgePort(edge);
    flowEdges.value = flowEdges.value.filter((e) => e.id !== edgeId);
  });
  selectedEdgeId.value = '';
}

// #9 删除一个 Cell (节点): 连带删掉它的所有连线, 并解绑引用它的工序端口 (模型一致)。
/**
 * 删除节点后要顺手清掉指向它的回料规则 —— 留着就是一批永远选不掉的幽灵 id,
 * 同时也是「孤儿 focus => 全画布变白」的另一个入口(§9)。
 */
function pruneReworkPoliciesAfterRemoval(): void {
  const { updates } = pruneReworkPolicies(stripBomOverlay(flowNodes.value));
  updates.forEach((update) => {
    const target = flowNodes.value.find((candidate) => candidate.id === update.processNodeId);
    if (!target) return;
    const data = target.data as ProcessNodeData;
    if (update.policy === null) delete (data as Record<string, unknown>).reworkPolicy;
    else data.reworkPolicy = update.policy;
  });
}

function removeNode(nodeId: string): void {
  if (!canEdit.value) return;
  const node = flowNodes.value.find((n) => n.id === nodeId);
  if (!node) return;
  // ⛔ 浮层 cell 不是工艺定义的一部分, 不能被这条"移除 Workflow Cell"路径删除 ——
  // 且下面的确认框会读 processName/name 当标题, 对浮层 cell 显示会是「移除「腌制」…
  // 这不会删除工序/SKU 主数据」这种字面上真但语义上误导的话(它删的根本不是工序)。
  if (isBomOverlayNode(node)) return;
  // 承载点 1/3: 单个删物料 Cell —— 见 processesLosingLastOutput
  if (nodeKind(node) !== 'PROCESS'
    && blockedByLastOutputRule({ materialIds: new Set([nodeId]) })) return;
  const data = node.data as { name?: string; processName?: string } | undefined;
  const label = data?.name || data?.processName || '该 Cell';
  const touching = flowEdges.value.filter((e) => e.source === nodeId || e.target === nodeId).length;
  const doRemove = (): void => {
    mutate(() => {
      if (nodeKind(node) !== 'PROCESS') {
        // 物料 Cell: 删掉所有以它为 materialNodeId 的工序端口
        flowNodes.value.forEach((n) => {
          if (nodeKind(n) !== 'PROCESS') return;
          const d = n.data as ProcessNodeData;
          d.ports = d.ports.filter((p) => p.materialNodeId !== nodeId);
        });
      }
      flowNodes.value = flowNodes.value.filter((n) => n.id !== nodeId);
      flowEdges.value = flowEdges.value.filter((e) => e.source !== nodeId && e.target !== nodeId);
      pruneReworkPoliciesAfterRemoval();
    });
    // 删掉的可能正是当前聚焦的那个 —— 不重算就会「全部淡化」= 白屏(§9)。
    applyFocusClasses();
    if (reworkDrawerNodeId.value === nodeId) closeReworkDrawer(false);
    if (timeLimitDrawerNodeId.value === nodeId) closeTimeLimitDrawer(false);
    if (selectedNodeId.value === nodeId) selectedNodeId.value = '';
    if (!flowEdges.value.some((edge) => edge.id === selectedEdgeId.value)) clearEdgeSelection();
    clearPublishBindingError(nodeId);
  };
  const impact = touching > 0 ? `并同时移除 ${touching} 条相连连线` : '（当前没有相连连线）';
  ElMessageBox.confirm(
    `确认从当前 Workflow 草稿移除「${label}」${impact}？这不会删除工序/SKU 主数据，删除后可用「撤销」恢复。`,
    '移除 Workflow Cell',
    { type: 'warning', confirmButtonText: '从草稿移除', cancelButtonText: '取消' },
  ).then(doRemove).catch(() => { /* 取消 */ });
}

function removeSelectedElements(): void {
  if (!canEdit.value) return;
  // ⛔ 防御性过滤: selectedCellIds 理论上不该再混进浮层 id(onNodeClick/框选都已挡住),
  // 这里再筛一次是不假设那两道门永远不会被将来的改动绕开(同 removeNode 的早退)。
  const ids = selectedCellIds.value.filter((id) => !isBomOverlayNode({ id }));
  const explicitlySelectedEdges = new Set(
    selectedEdgeIds.value.filter((edgeId) => {
      const edge = flowEdges.value.find((candidate) => candidate.id === edgeId);
      return edge != null && !isBomOverlayEdge(edge);
    }),
  );
  if (ids.length === 0 && explicitlySelectedEdges.size === 0) return;
  const idSet = new Set(ids);
  const materialIds = new Set(flowNodes.value
    .filter((node) => idSet.has(node.id) && nodeKind(node) !== 'PROCESS')
    .map((node) => node.id));
  const removedEdgeIds = new Set(flowEdges.value
    .filter((edge) => explicitlySelectedEdges.has(edge.id) || idSet.has(edge.source) || idSet.has(edge.target))
    .map((edge) => edge.id));
  // 承载点 2/3: 框选批量删。除了被选中的物料 Cell, 单独选中的**连线**也会经
  // detachEdgePort 摘掉端口, 所以两种都要算进判据, 否则「只框那根线」就是绕过口。
  const removedPortIds = new Set(flowEdges.value
    .filter((edge) => removedEdgeIds.has(edge.id) && edge.sourceHandle)
    .map((edge) => edge.sourceHandle as string));
  if (blockedByLastOutputRule({
    materialIds: materialIds, portIds: removedPortIds, processIds: idSet,
  })) return;
  const doRemove = (): void => {
    mutate(() => {
      flowEdges.value.filter((edge) => removedEdgeIds.has(edge.id)).forEach(detachEdgePort);
      flowNodes.value.forEach((node) => {
        if (nodeKind(node) !== 'PROCESS' || idSet.has(node.id)) return;
        const data = node.data as ProcessNodeData;
        data.ports = data.ports.filter((port) => !materialIds.has(port.materialNodeId));
      });
      flowNodes.value = flowNodes.value.filter((node) => !idSet.has(node.id));
      flowEdges.value = flowEdges.value.filter((edge) => !removedEdgeIds.has(edge.id));
    });
    if (idSet.has(selectedNodeId.value)) selectedNodeId.value = '';
    if (!flowEdges.value.some((edge) => edge.id === selectedEdgeId.value)) clearEdgeSelection();
    ids.forEach(clearPublishBindingError);
    ElMessage.success(`已删除 ${ids.length} 个 Cell、${removedEdgeIds.size} 条线，可用“撤销”恢复`);
  };
  ElMessageBox.confirm(
    `确定删除已选的 ${ids.length} 个 Cell 和 ${removedEdgeIds.size} 条线？删除 Cell 时关联线会一并删除，可用“撤销”恢复。`,
    '批量删除所选内容',
    { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' },
  ).then(doRemove).catch(() => { /* 取消 */ });
}

function onEditorKeydown(event: KeyboardEvent): void {
  if (bomDetailVisible.value) return;
  if (event.key !== 'Delete' && event.key !== 'Backspace') return;
  const tag = (event.target as HTMLElement | null)?.tagName;
  if (tag === 'INPUT' || tag === 'TEXTAREA') return; // 输入框里删字不误删
  if (interactionMode.value === 'SELECT' && selectedSelectionCount.value > 0) {
    event.preventDefault();
    removeSelectedElements();
  } else if (selectedEdgeId.value) {
    event.preventDefault();
    removeEdgeById(selectedEdgeId.value);
  } else if (selectedNodeId.value) {
    event.preventDefault();
    removeNode(selectedNodeId.value);
  }
}

/** 连接成功后对新端口 handle 做一次 scale 脉冲 (咬合反馈), 尊重 reduced-motion */
function pulseHandle(processId: string, portId: string): void {
  if (!portId || prefersReducedMotion() || !canvasRef.value) return;
  nextTick(() => {
    const el = canvasRef.value?.querySelector(`[data-nodeid="${processId}"] [data-handleid="${portId}"]`)
      || canvasRef.value?.querySelector(`.vue-flow__handle[data-handleid="${portId}"]`);
    if (!el) return;
    gsapCtx?.add(() => {
      gsap.fromTo(el, { scale: 1 }, { scale: 1.35, duration: 0.15, yoyo: true, repeat: 1, ease: 'power1.out', transformOrigin: 'center' });
    });
  });
}

function addStandaloneRaw(): void {
  const rawCount = flowNodes.value.filter((node) => node.data?.kind === 'RAW_MATERIAL').length;
  const owner = rawOwnerMode.value && rawCount === 0
    ? rawMaterialOptions.value.find((item) => item.id === props.productTypeId)
    : undefined;
  mutate(() => {
    const count = rawCount;
    flowNodes.value.push({
      id: `material:raw:${nextGraphIdSeed()}`,
      type: 'material',
      position: { x: 32, y: 32 + count * 160 },
      data: {
        kind: 'RAW_MATERIAL',
        name: owner?.name || `入口原料 ${count + 1}`,
        skuId: owner?.id || '',
        skuCode: owner?.code || '待绑定原料 SKU',
        bound: Boolean(owner),
        baseUnit: workflowReportingUnit('RAW_MATERIAL', owner?.unit || 'kg'),
      },
    });
  });
}

function openAddProcess(materialNodeId: string): void {
  if (!canEdit.value) return;
  processSourceMaterialId.value = materialNodeId;
  selectedWorkProcessId.value = '';
  processCreateMode.value = 'existing';
  newProcessForm.value = { name: '', processCategory: '', outputKind: 'SEMI_FINISHED' };
  processDialogVisible.value = true;
}

function confirmAddProcess(): void {
  const source = flowNodes.value.find((node) => node.id === processSourceMaterialId.value);
  const workProcess = workProcessOptions.value.find((item) => item.id === selectedWorkProcessId.value);
  if (!source || !workProcess) return;
  mutate(() => {
    const branch = createProcessBranch({
      source: serializeFlowNode(source),
      workProcess,
      productTypeId: props.productTypeId,
      productName: props.productName || props.productTypeId,
      productUnit: finishedGoodSkuOptions.value.find((option) => option.id === props.productTypeId)?.unit || '',
      timestamp: nextGraphIdSeed(),
    });
    flowNodes.value.push(
      {
        id: branch.processNode.id,
        type: 'process',
        position: branch.processNode.position,
        data: {
          ...toPlainWorkflowValue(branch.processNode.data),
          kind: branch.processNode.kind,
        },
      },
      {
        id: branch.outputNode.id,
        type: 'material',
        position: branch.outputNode.position,
        data: {
          ...toPlainWorkflowValue(branch.outputNode.data),
          kind: branch.outputNode.kind,
        },
      },
    );
    flowEdges.value.push(
      ...branch.edges.map((edge) => ({
        ...edge,
        markerEnd: MarkerType.ArrowClosed,
        style: { stroke: '#1b65a8', strokeWidth: 2 },
      })),
    );
  });
  processDialogVisible.value = false;
}

/**
 * 加原料 Cell 的入口。
 *
 * 这道工序**已经有原料**时先问清关系(替代料 / 并列投入), 因为这两件事对需求与成本
 * 的算法完全不同: 替代料是二选一, 合成一个逻辑投入; 并列投入各自是独立需求。
 * 系统以前不问, 于是两种情况长得一模一样, `logicalRootCount()` 只能一律按 +1 算。
 *
 * ⛔ 弹窗只是录入体验, **不是约束**: AI 画布工具是第二个写图入口, 完全绕过这里。
 *    合法性(自引用/悬空/指向非原料/成链)由后端 ProductProcessWorkflowValidator 保证。
 */
function addInputToProcess(processId: string): void {
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process) return;
  const mainMaterial = primaryRawInputOf(process);
  const inputPorts = ((process.data as ProcessNodeData).ports || [])
    .filter((port) => port.direction === 'INPUT');
  // Existing non-RAW upstreams keep the legacy direct RAW route. A truly empty
  // process still opens the chooser so the external SEMI_FINISHED route remains reachable.
  if (!mainMaterial && inputPorts.length > 0) {
    createRawInputCell(processId, { skuId: '', substituteOfNodeId: '' });
    return;
  }
  Object.assign(rawInputDialog, {
    visible: true,
    processId,
    processName: String((process.data as ProcessNodeData).processName || '工序'),
    mainMaterialNodeId: mainMaterial?.id || '',
    mainMaterialName: String(mainMaterial?.data?.name || '主料'),
    skuId: '',
    inputSource: 'RAW_MATERIAL',
    relation: '',
  });
}

/**
 * 这道工序上「可以被替代」的那个原料 —— 按投入端口顺序取第一个真原料 Cell。
 * 已经是别人替代料的 Cell 不能当主料: 替代关系只允许一层(后端同样拒绝成链)。
 */
function primaryRawInputOf(process: Node): Node | null {
  const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
  const inputs = (data.ports || [])
    .filter((port) => port.direction === 'INPUT')
    .sort((left, right) => left.ordinal - right.ordinal);
  for (const port of inputs) {
    const material = flowNodes.value.find((node) => node.id === port.materialNodeId);
    if (!material || material.data?.kind !== 'RAW_MATERIAL') continue;
    const substituteOf = String((material.data as MaterialNodeData)?.substituteOfNodeId || '');
    if (substituteOf) continue;
    return material;
  }
  return null;
}

function closeRawInputDialog(): void {
  rawInputDialog.visible = false;
}

function confirmAddRawInput(): void {
  if (!rawInputDialogReady.value) return;
  if (rawInputDialog.inputSource === 'EXTERNAL') {
    const option = externalSemiInputOptions.value.find((item) => item.id === rawInputDialog.skuId);
    if (!option || classifyOutputSkuCategory(option.productCategory) !== 'SEMI_FINISHED'
      || option.isActive === false || !option.unit?.trim()
      || workflowReportingUnit('SEMI_FINISHED', option.unit) !== 'kg') {
      ElMessage.warning('请选择当前工厂启用且按 kg 投入的半成品 SKU');
      return;
    }
    const duplicate = flowNodes.value.some((node) => (
      node.data?.kind === 'SEMI_FINISHED'
      && (node.data as MaterialNodeData).inputSource === 'EXTERNAL'
      && String(node.data?.skuId || '') === option.id
    ));
    if (duplicate) {
      ElMessage.warning('该外部半成品 SKU 已在当前 Workflow 中使用');
      return;
    }
    createExternalSemiInputCell(rawInputDialog.processId, option);
    closeRawInputDialog();
    return;
  }
  const option = rawMaterialOptions.value.find((item) => item.id === rawInputDialog.skuId);
  if (!option) {
    ElMessage.warning('请选择一个原料 SKU');
    return;
  }
  const duplicate = flowNodes.value.some((node) => (
    node.data?.kind === 'RAW_MATERIAL'
    && String(node.data?.skuId || '') === option.id
  ));
  if (duplicate) {
    ElMessage.warning('该原料已在当前 Workflow 中使用');
    return;
  }
  createRawInputCell(rawInputDialog.processId, {
    skuId: option.id,
    substituteOfNodeId: rawInputDialog.relation === 'SUBSTITUTE'
      ? rawInputDialog.mainMaterialNodeId
      : '',
  });
  closeRawInputDialog();
}

function createExternalSemiInputCell(processId: string, option: SkuOption): void {
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process || !option.unit?.trim()) return;
  mutate(() => {
    const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
    const inputCount = data.ports.filter((port) => port.direction === 'INPUT').length;
    const timestamp = nextGraphIdSeed();
    const materialId = `material:external-semi:${timestamp}`;
    const portId = `input:${timestamp}`;
    const unit = workflowReportingUnit('SEMI_FINISHED', option.unit);
    const materialData: MaterialNodeData & {
      kind: 'SEMI_FINISHED';
      inputSource: 'EXTERNAL';
    } = {
      kind: 'SEMI_FINISHED',
      inputSource: 'EXTERNAL',
      name: option.name,
      skuId: option.id,
      skuCode: option.code || option.id,
      specification: option.specification,
      bound: true,
      baseUnit: unit,
    };
    flowNodes.value.push({
      id: materialId,
      type: 'material',
      position: snapPosition({ x: process.position.x - 240, y: process.position.y + inputCount * 160 }),
      data: materialData,
    });
    data.ports = [
      ...data.ports,
      {
        id: portId,
        direction: 'INPUT',
        materialNodeId: materialId,
        materialKind: 'SEMI_FINISHED',
        skuId: option.id,
        materialName: option.name,
        unit,
        ordinal: inputCount,
      },
    ];
    flowEdges.value.push(flowEdge(materialId, 'output', processId, portId));
  });
}

/**
 * 真正落图的那一步。弹窗与「无原料直接建」两条路都走它, 避免第二条路悄悄长出别的行为。
 */
function createRawInputCell(
  processId: string,
  options: { skuId: string; substituteOfNodeId: string },
): void {
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process) return;
  const option = options.skuId
    ? rawMaterialOptions.value.find((item) => item.id === options.skuId)
    : undefined;
  mutate(() => {
    const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
    const inputCount = data.ports.filter((port) => port.direction === 'INPUT').length;
    const timestamp = nextGraphIdSeed();
    const materialId = `material:input:${timestamp}`;
    const portId = `input:${timestamp}`;
    const unit = option
      ? workflowReportingUnit('RAW_MATERIAL', option.unit || 'kg')
      : 'kg';
    const materialData: MaterialNodeData & { kind: 'RAW_MATERIAL' } = option
      ? {
        kind: 'RAW_MATERIAL', name: option.name, skuId: option.id,
        skuCode: option.code || option.id, bound: true, baseUnit: unit,
      }
      : {
        kind: 'RAW_MATERIAL', name: `追加投入 ${inputCount + 1}`, skuId: '',
        skuCode: '待绑定原料 SKU', bound: false, baseUnit: unit,
      };
    if (options.substituteOfNodeId) {
      materialData.substituteOfNodeId = options.substituteOfNodeId;
    }
    flowNodes.value.push({
      id: materialId,
      type: 'material',
      position: snapPosition({ x: process.position.x - 240, y: process.position.y + inputCount * 160 }),
      data: materialData,
    });
    data.ports = [
      ...data.ports,
      { id: portId, direction: 'INPUT', materialNodeId: materialId, unit, ordinal: inputCount },
    ];
    flowEdges.value.push(flowEdge(materialId, 'output', processId, portId));
  });
}

/**
 * 工序「产出分流」—— 主产出/副产/回料走**同一条路径**, 只差 data 上的一个标记。
 *
 * 2026-08-07 阶段 2: 副产从 BOM 浮层(`bom-overlay:byp:*`)改成真实产出节点。
 * 设计定稿要求「复用已有的『＋ 产出 Cell（分流）』入口, 不新造入口」——
 * 所以这里不是新写一个 addByproductToProcess, 而是给同一个函数加一个 flag:
 * 节点 id 规则、端口构造、连边、mutate 置 dirty 全部共用。副产因此天然继承
 * 主产出已有的一切(图校验、拓扑、SKU 必填、发布前检查), 不需要为它开特例。
 *
 * 为什么不是 `kind: 'BYPRODUCT'`: 见 MaterialNodeData.isByproduct 的注释 ——
 * 副产是与材质分类正交的标记, 不是第 5 种 kind。
 *
 * 2026-08-28: 回料(isRework)照同一形状加了第三个 flag —— 同样不新造入口/函数。
 * ⛔ 回料与副产刻意分开两个键, 不合并: 副产端口会被后端 getOutputOptions 过滤掉
 * (不出现在报工屏), 回料端口必须留在选项里让操作员填数, 合并会让回料要么进不了
 * 报工屏、要么丢掉成本。
 */
function addOutputToProcess(
  processId: string,
  options: { byproduct?: boolean; defective?: boolean; rework?: boolean } = {},
): void {
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process) return;
  const isByproduct = options.byproduct === true;
  // 不良品 = 剔出来、**还没复查**的那部分。⛔ 不判废也不是不入库 —— 它照常报工、照常入库
  // 「存着」, 靠的就是后端对没有标记的半成品产出的默认处理(workflowOutputOptions 只滤副产)。
  const isDefective = options.defective === true;
  // 回料 = 复查过、确定要回投的那部分。与副产刻意分开:
  // 副产端口会被后端 getOutputOptions 过滤掉, 回料端口必须留在选项里让操作员填数。
  const isRework = options.rework === true;
  // 建了副产 cell 才去拉副产档案 —— 不建就不请求。⚠️ 不 await: 建节点必须立即可见,
  // 档案回来后下拉自然填充; 真空列表的解释文案由节点自己给(见 WorkflowMaterialNode)。
  if (isByproduct) void ensureByproductMaterialOptions();
  mutate(() => {
    const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
    const outputCount = data.ports.filter((port) => port.direction === 'OUTPUT').length;
    const byproductCount = flowNodes.value.filter(
      (node) => node.type === 'material' && (node.data as MaterialNodeData)?.isByproduct === true,
    ).length;
    const reworkCount = flowNodes.value.filter(
      (node) => node.type === 'material' && (node.data as MaterialNodeData)?.isRework === true,
    ).length;
    const defectiveCount = flowNodes.value.filter(
      (node) => node.type === 'material' && (node.data as MaterialNodeData)?.isDefective === true,
    ).length;
    const timestamp = nextGraphIdSeed();
    const materialId = `material:output:${timestamp}`;
    const portId = `output:${timestamp}`;
    flowNodes.value.push({
      id: materialId,
      type: 'material',
      position: snapPosition({ x: process.position.x + 480, y: process.position.y + outputCount * 160 }),
      data: {
        kind: 'SEMI_FINISHED',
        name: isByproduct
          ? `副产 ${byproductCount + 1}`
          : isDefective
            ? `不良品 ${defectiveCount + 1}`
            : isRework
              ? `回料 ${reworkCount + 1}`
              : `产出半成品 ${outputCount + 1}`,
        skuId: '',
        skuCode: '待选择或现场创建 SKU',
        bound: false,
        baseUnit: 'kg',
        ...(isByproduct ? { isByproduct: true } : {}),
        ...(isDefective ? { isDefective: true } : {}),
        ...(isRework ? { isRework: true } : {}),
      },
    });
    data.ports = [
      ...data.ports,
      {
        id: portId, direction: 'OUTPUT', materialNodeId: materialId, materialKind: 'SEMI_FINISHED',
        unit: 'kg', ordinal: outputCount,
      },
    ];
    flowEdges.value.push(flowEdge(processId, portId, materialId, 'input'));
  });
}

/**
 * 从工序 Cell 内的产出行移除一个产出 —— `addOutputToProcess` 的反向操作。
 *
 * <p>🔴 2026-09-03 客户实拍:「点了加号之后这个就没途径删掉了」。产出 Cell 建的是
 * 画布上另一个物料节点(x+480 处), 删除入口只长在那个节点上, 而加号长在工序 Cell 里 ——
 * 于是用户在加号旁边找不到任何删除的办法。
 *
 * <p>⛔ 这里**不自己删端口**, 而是把 portId 换成它的 materialNodeId 再交给
 * {@link removeNode}。「每道工序至少保留一个产出」那条规则只认三个承载点
 * (removeNode / removeSelectedElements / removeEdgeById), 在这里另写一套删除逻辑
 * 就是给它开第四个缺口 —— 确认框、撤销、连线清理也会跟着各自漂一份(形态 D)。
 */
function removeOutputPort(processId: string, portId: string): void {
  if (!canEdit.value) return;
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process) return;
  const port = (process.data as ProcessNodeData).ports.find((candidate) => candidate.id === portId);
  // 存量图里可能有没挂物料节点的孤儿端口 —— 那种情况下没有可删的节点, 直接不响应,
  // ⛔ 不要退化成「删端口」: 那正好绕开上面说的那条规则。
  if (!port?.materialNodeId) return;
  removeNode(port.materialNodeId);
}

/**
 * WorkflowMaterialNode 的**共享 prop 集合**。融合外壳与普通形态各挂一次组件,
 * 但 prop 清单只写在这里一份 —— 复制第二份 20 行的 prop 列表就是形态 D(它一定会漂)。
 */
function materialNodeProps(slotProps: { id: string; data: Record<string, unknown>; selected?: boolean }) {
  const data = slotProps.data as MaterialNodeData & { kind: ProductProcessNodeKind };
  const status = bomStatusBySku.value[String(data.skuId || '')];
  return {
    kind: data.kind as Exclude<ProductProcessNodeKind, 'PROCESS'>,
    data,
    selected: slotProps.selected,
    canWrite: canEdit.value,
    connectingFromKind: connectingFromKind.value,
    rawMaterialOptions: rawMaterialOptions.value,
    rawMaterialSegments: rawMaterialSegments.value,
    excludedRawMaterialIds: usedRawMaterialIdsExcept(slotProps.id),
    bomRawMaterialIds: bomRawMaterialIdList.value,
    semiOptions: semiFinishedSkuOptions.value,
    finishedOptions: finishedGoodSkuOptions.value,
    byproductOptions: byproductMaterialOptions.value,
    unitError: unitIssueForNode(slotProps.id),
    validationError: publishBindingErrorForNode(slotProps.id),
    validationAttention: publishBindingAttentionNodeIds.value.has(slotProps.id),
    bomStatusText: bomBubbleNeedsAction(status) ? bomBubbleText(status) : '',
    bomStatusCanActivate: !!status?.notice,
    bomStatusActivating: activatingBomDraft.value,
  };
}

/** 融合窄条的展开/收起 —— 三类共用一个开关, 且**不碰视口**(§10)。 */
function toggleFusedCollapsed(collapseKey: string, next?: boolean): void {
  const target = typeof next === 'boolean' ? next : !isFusedCollapsed(collapseKey);
  // ⛔ 这里绝不调用 handleAutoLayout / fitCanvas / fitView。几何全在 CSS,
  //    node position 一个都不动; withPreservedViewport 是万一 VueFlow 重新测量时的第二道保险。
  void withPreservedViewport(() => { setFusedCollapsed(collapseKey, target); });
}

/** 窄条第一行的类型小标签。措辞照已确认原型: 「副产 Cell / 不良品结果 / 回料产出 Cell」。 */
function specialOutputEyebrow(data: MaterialNodeData): string {
  if (data.isRework) return '回料产出 Cell';
  if (data.isDefective) return '不良品 Cell';
  return '副产 Cell';
}

/**
 * 窄条第三行的灰色细节 —— ⛔ 不再重复类型和名称。
 * 那两段现在有自己的行(eyebrow / title), 把它们再拼进这一行就是同一个信息三份,
 * 而它正是 owner 说「特别挤」的直接原因。
 */
function specialOutputSummary(nodeId: string, data: MaterialNodeData): string {
  const sku = String(data.skuCode || data.skuId || '');
  if (data.isRework) {
    const count = reworkTargetCountFor(nodeId);
    const target = count === 0 ? '未配置回投目标' : `可回投 ${count} 道工序`;
    return sku ? `${sku} · ${target}` : target;
  }
  // 不良品与普通产出一样按 SKU 绑定 —— 它没有额外配置项, 所以细节行就到绑定状态为止。
  return sku ? `${sku} · 已绑定物料` : '未选择物料';
}

function specialOutputFullLabel(nodeId: string, data: MaterialNodeData): string {
  const state = isFusedCollapsed(nodeId) ? '展开' : '收起';
  return `${state}特殊产出附属卡片：${specialOutputSummary(nodeId, data)}`;
}

// -- 特殊产出统一入口(§7) ------------------------------------------------
const specialOutputChooserVisible = ref(false);
const specialOutputTargetProcessId = ref<string | null>(null);

/** 工序底部那个常驻入口 —— 只弹选择器, 不在这里建任何节点。 */
function openSpecialOutputChooser(processId: string): void {
  if (!canEdit.value) return;
  specialOutputTargetProcessId.value = processId;
  specialOutputChooserVisible.value = true;
}

/**
 * 选中一类之后立即进入**该类的真实配置**, 不是只生成一个空壳 Cell(§7)。
 *
 * ⛔ 三类走的仍然是 `addOutputToProcess` 这一条路径, 只差 data 上的一个标记 ——
 *    这里不新造 addByproductToProcess / addReworkToProcess。
 */
function chooseSpecialOutput(kind: SpecialOutputKind): void {
  const processId = specialOutputTargetProcessId.value;
  // 三类都可用 —— ⛔ 不要在这里加「这一类还不能用」的分支。不良品走的是后端对
  // 无标记半成品产出的默认路径(报工选项 + semi_finished_inventory), 见 workflowSpecialOutputs.ts。
  specialOutputOption(kind);
  if (!processId || !canEdit.value) return;
  specialOutputChooserVisible.value = false;
  const createdBefore = new Set(flowNodes.value.map((node) => node.id));
  addOutputToProcess(processId, kind === 'byproduct'
    ? { byproduct: true }
    : kind === 'defective'
      ? { defective: true }
      : { rework: true });
  const created = flowNodes.value.find((node) => !createdBefore.has(node.id));
  if (!created) return;
  // 副产/不良品的配置就在它自己的 Cell 上(选物料/选 SKU); 回料要选目标工序, 直接把抽屉打开。
  if (kind === 'rework') void openReworkDrawer(created.id);
}

/**
 * 回料计量单位候选。**来自后端单位目录 `unitCatalog`**, ⛔ 不手写一份清单 ——
 * 手写清单就是缺陷源(workflowUnits.ts 的 CHINESE_UNIT_LABELS 已经因此漏过 pack/roll)。
 * 目录还没加载出来时至少给当前节点已有的单位, 不给一个空下拉。
 */
const reworkUnitOptions = computed<string[]>(() => {
  const fromCatalog = unitCatalog.value
    .map((item) => String((item as { code?: string; unitCode?: string }).code
      ?? (item as { unitCode?: string }).unitCode ?? ''))
    .filter(Boolean);
  const current = String((reworkDrawerNode.value?.data as MaterialNodeData | undefined)?.baseUnit || '');
  return [...new Set([...(current ? [current] : []), ...fromCatalog])];
});

// -- 工序时限抽屉(食品 DAG 缺口 14) ---------------------------------------
const timeLimitDrawerVisible = ref(false);
const timeLimitDrawerNodeId = ref<string | null>(null);
const timeLimitDrawerNode = computed(() => (timeLimitDrawerNodeId.value
  ? flowNodes.value.find((node) => node.id === timeLimitDrawerNodeId.value) ?? null
  : null));
const timeLimitDrawerPorts = computed<TimeLimitPortRow[]>(() => {
  const data = timeLimitDrawerNode.value?.data as ProcessNodeData | undefined;
  return (data?.ports ?? []).filter((port) => port.direction === 'INPUT').map((port) => {
    // 新连的端口上还没有 materialKind / materialName, 以物料 Cell 为准
    const material = flowNodes.value.find((node) => node.id === port.materialNodeId);
    return {
      portId: port.id,
      materialName: String(material?.data?.name || port.materialName || ''),
      raw: (nodeKind(material) || port.materialKind) === 'RAW_MATERIAL',
      limit: port.timeLimit ?? null,
    };
  });
});

function openTimeLimitDrawer(processId: string): void {
  timeLimitDrawerNodeId.value = processId;
  timeLimitDrawerVisible.value = true;
}

function closeTimeLimitDrawer(visible: boolean): void {
  timeLimitDrawerVisible.value = visible;
  if (!visible) timeLimitDrawerNodeId.value = null;
}

function saveTimeLimits(limits: Record<string, WorkflowPortTimeLimit | null>): void {
  const processId = timeLimitDrawerNodeId.value;
  const data = timeLimitDrawerNode.value?.data as ProcessNodeData | undefined;
  if (!processId || !data || !canEdit.value) return;
  updateProcessData(processId, {
    ports: data.ports.map((port) => {
      if (!(port.id in limits)) return port;
      const { timeLimit: _previous, ...rest } = port;
      const next = limits[port.id];
      return next ? { ...rest, timeLimit: next } : rest;
    }),
  });
}

// -- 回料配置抽屉(§8) ----------------------------------------------------
const reworkDrawerVisible = ref(false);
const reworkDrawerNodeId = ref<string | null>(null);

const reworkDrawerNode = computed(() => (reworkDrawerNodeId.value
  ? flowNodes.value.find((node) => node.id === reworkDrawerNodeId.value) ?? null
  : null));

const reworkDrawerContext = computed<ReworkTargetContext>(() => (reworkDrawerNodeId.value
  ? deriveReworkTargetContext(flowNodes.value, flowEdges.value, reworkDrawerNodeId.value)
  : {
    reworkNodeId: '', sourceProcessNodeId: null, sourceRouteProductTypeIds: [],
    groups: [], selectedCount: 0, totalCount: 0,
  }));

/**
 * 抽屉里点「＋ 现场创建半成品 SKU」。
 *
 * ⛔ 不在抽屉里另造一套创建流程 —— 复用画布已有的那条(`selectOutputSku` 的
 *    `CREATE_SKU_SENTINEL` 分支)。回料 Cell 本来就是它 owner 工序的一个产出端口,
 *    所以按 node id 找回那个端口就能进同一条路。
 * 创建成功后 SKU 写回节点 data, 抽屉的 draftSkuId 由 visible/nodeId 的 watch 带回来。
 */
async function onReworkCreateSku(): Promise<void> {
  const nodeId = reworkDrawerNodeId.value;
  if (!nodeId) return;
  await selectMaterialSku(nodeId, CREATE_SKU_SENTINEL);
}

/** 已允许回投的目标工序数 —— 展示用, 真值在各工序的 reworkPolicy 上。 */
function reworkTargetCountFor(nodeId: string): number {
  return selectedTargetProcessIds(flowNodes.value, nodeId).length;
}

/**
 * 打开抽屉只改内部呈现, ⛔ 不许顺手 fit/居中 —— 用 withPreservedViewport 兜住
 * 抽屉导致的任何测量漂移(§10)。
 */
async function openReworkDrawer(reworkNodeId: string): Promise<void> {
  reworkDrawerNodeId.value = reworkNodeId;
  await withPreservedViewport(() => { reworkDrawerVisible.value = true; });
  focusReworkWhole(reworkNodeId);
}

/** 关闭抽屉必须清空 hover/locked focus, 恢复全部 Cell(§8)。 */
function closeReworkDrawer(visible: boolean): void {
  reworkDrawerVisible.value = visible;
  if (!visible) { reworkDrawerNodeId.value = null; clearFocus(); }
}

/** 悬停目标行 -> 临时聚焦; 移出恢复。⛔ 只改 opacity, 不动画布位置。 */
function onReworkHoverTarget(processNodeId: string | null): void {
  const reworkNodeId = reworkDrawerNodeId.value;
  if (!reworkNodeId) return;
  if (focusLockedIds.value) return;   // 已锁定时悬停不再抢焦点
  focusHoverIds.value = processNodeId
    ? focusReworkTarget(reworkNodeId, processNodeId)
    : focusSetFor([reworkNodeId,
      ...(sourceProcessOfRework(flowNodes.value, flowEdges.value, reworkNodeId) ? [
        sourceProcessOfRework(flowNodes.value, flowEdges.value, reworkNodeId) as string] : []),
      ...selectedTargetProcessIds(flowNodes.value, reworkNodeId)]);
}

/**
 * 点击行内「定位」: 锁定聚焦 + 把目标工序平滑移进可视区; 再次点击取消锁定。
 *
 * ⛔ 这是**用户明确要求的定位**, 与勾选 checkbox 严格分开(§8) ——
 *    勾选一次都不许缩放/平移画布。
 */
async function onReworkToggleLocate(processNodeId: string): Promise<void> {
  const reworkNodeId = reworkDrawerNodeId.value;
  if (!reworkNodeId) return;
  if (focusLockedTargetId.value === processNodeId) {
    focusLockedTargetId.value = null;
    focusLockedIds.value = null;
    return;
  }
  focusLockedTargetId.value = processNodeId;
  focusLockedIds.value = focusReworkTarget(reworkNodeId, processNodeId);
  if (typeof fitView === 'function') {
    await fitView({ nodes: [processNodeId], padding: 0.45, duration: 400, maxZoom: 1.1 });
  }
}

/**
 * 保存回料配置 —— **更新同一组规则, 不重复创建 node/edge, 也不重复追加规则**(§7)。
 * 没有目标工序时 fail closed, 在抽屉里就按不下保存, 这里再挡一次。
 */
function saveReworkConfig(payload: {
  name: string; skuId: string; unit: string;
  targets: Array<{ processNodeId: string; inputRatioPercent: number }>;
}): void {
  const reworkNodeId = reworkDrawerNodeId.value;
  const node = reworkDrawerNode.value;
  if (!reworkNodeId || !node || !canEdit.value) return;
  // ⛔ 目标为空**照样保存**: 回料是可选项, 不许拦(owner 2026-09-01 裁定)。
  const { updates } = planReworkTargetWrites(flowNodes.value, reworkNodeId, payload.targets);
  mutate(() => {
    Object.assign(node.data as MaterialNodeData, {
      name: payload.name,
      ...(payload.skuId ? { skuId: payload.skuId, bound: true } : {}),
      ...(payload.unit ? { baseUnit: payload.unit } : {}),
    });
    updates.forEach((update) => {
      const target = flowNodes.value.find((candidate) => candidate.id === update.processNodeId);
      if (!target) return;
      const data = target.data as ProcessNodeData;
      if (update.policy === null) delete (data as Record<string, unknown>).reworkPolicy;
      else data.reworkPolicy = update.policy;
    });
  });
  focusReworkWhole(reworkNodeId);
}

function updateProcessData(processId: string, patch: Partial<ProcessNodeData>): void {
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process) return;
  mutate(() => {
    process.data = { ...process.data, ...toPlainWorkflowValue(patch), kind: 'PROCESS' };
  });
}

/**
 * 副产 cell 选物料。**刻意不复用 selectRawSku** —— 那个函数带两件 RAW_MATERIAL 专属的事:
 * 「同一原料不能在本 Workflow 里用两次」的去重, 以及把新单位回写进所有工序的投入端口。
 * 副产是产出侧, 两件都不该发生(同一副产可以从两道工序各出一份; 它的单位不是任何工序的投入单位)。
 */
function selectByproductSku(materialNodeId: string, materialTypeId: string): void {
  const node = flowNodes.value.find((item) => item.id === materialNodeId);
  const option = byproductMaterialOptions.value.find((item) => item.id === materialTypeId);
  if (!node || !option) return;
  mutate(() => {
    Object.assign(node.data, {
      name: option.name,
      skuId: option.id,
      skuCode: option.code || option.id,
      baseUnit: option.unit || String(node.data?.baseUnit || 'kg'),
      bound: true,
    });
  });
}

function selectRawSku(materialNodeId: string, skuId: string): void {
  const material = flowNodes.value.find((node) => node.id === materialNodeId);
  const option = rawMaterialOptions.value.find((item) => item.id === skuId);
  if (!material || !option) return;
  const duplicate = flowNodes.value.some((node) => (
    node.id !== materialNodeId
    && node.data?.kind === 'RAW_MATERIAL'
    && String(node.data?.skuId || '') === skuId
  ));
  if (duplicate) {
    ElMessage.warning('该原料已在当前 Workflow 中使用');
    return;
  }
  const nextUnit = workflowReportingUnit(
    'RAW_MATERIAL',
    option.unit || String(material.data?.baseUnit || 'kg'),
  );
  mutate(() => {
    Object.assign(material.data, {
      name: option.name,
      skuId: option.id,
      skuCode: option.code || option.id,
      baseUnit: nextUnit,
      bound: true,
    });
    flowNodes.value.filter((node) => node.data?.kind === 'PROCESS').forEach((node) => {
      const data = node.data as ProcessNodeData & { kind: 'PROCESS' };
      data.ports.forEach((port) => {
        if (port.materialNodeId === materialNodeId) port.unit = nextUnit;
      });
      const primaryInput = data.ports.filter((port) => port.direction === 'INPUT')
        .sort((left, right) => left.ordinal - right.ordinal)[0];
      if (primaryInput) data.inputUnit = primaryInput.unit;
    });
  });
  clearPublishBindingError(materialNodeId);
}

function findOutputPortOwner(materialNodeId: string): SkuBindingTarget | null {
  for (const node of flowNodes.value) {
    if (node.data?.kind !== 'PROCESS') continue;
    const data = node.data as ProcessNodeData & { kind: 'PROCESS' };
    const port = data.ports.find(
      (candidate) => candidate.direction === 'OUTPUT' && candidate.materialNodeId === materialNodeId,
    );
    if (port) return { processId: node.id, portId: port.id };
  }
  return null;
}

async function selectMaterialSku(materialNodeId: string, skuId: string): Promise<void> {
  if (!canEdit.value) return;
  const owner = findOutputPortOwner(materialNodeId);
  if (!owner) {
    ElMessage.warning('未找到该产出 Cell 对应的工序，无法绑定 SKU');
    return;
  }
  await selectOutputSku(owner.processId, owner.portId, skuId);
}

function processOutputKind(processData: ProcessNodeData): WorkProcessOutputMaterialKind | null {
  const primaryOutput = processData.ports
    .filter((candidate) => candidate.direction === 'OUTPUT')
    .sort((left, right) => left.ordinal - right.ordinal)[0];
  const snapshotKind = primaryOutput?.materialKind;
  if (snapshotKind === 'SEMI_FINISHED' || snapshotKind === 'FINISHED_GOOD') {
    return snapshotKind;
  }
  const materialKind = flowNodes.value.find(
    (node) => node.id === primaryOutput?.materialNodeId,
  )?.data?.kind;
  if (materialKind === 'SEMI_FINISHED' || materialKind === 'FINISHED_GOOD') {
    return materialKind;
  }
  // The oldest legacy nodes may carry neither marker. Only then may the process
  // catalog provide its creation-time suggestion.
  return workProcessOptions.value.find(
    (option) => option.id === processData.workProcessId,
  )?.defaultOutputMaterialKind ?? null;
}

function isPrimaryOutputPort(processData: ProcessNodeData, portId: string): boolean {
  return processData.ports
    .filter((candidate) => candidate.direction === 'OUTPUT')
    .sort((left, right) => left.ordinal - right.ordinal)[0]?.id === portId;
}

async function ensurePrimaryOutputKind(
  processId: string,
  portId: string,
  nextKind: WorkProcessOutputMaterialKind,
): Promise<boolean> {
  const identity = currentLoadedIdentity();
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!identity || !process || process.data?.kind !== 'PROCESS') return false;
  const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
  if (!isPrimaryOutputPort(data, portId)) return true;

  const currentKind = processOutputKind(data);
  if (!needsPrimaryOutputKindUpdate(currentKind, nextKind, true)) return true;
  const currentLabel = currentKind === 'FINISHED_GOOD' ? '成品' : '半成品';
  const nextLabel = nextKind === 'FINISHED_GOOD' ? '成品' : '半成品';
  try {
    await ElMessageBox.confirm(
      `当前 Workflow 中，工序“${data.processName}”的主产出是“${currentLabel}”。是否将这个产出 Cell 改为${nextKind === 'FINISHED_GOOD' ? '成品' : '半成品'}并绑定所选 SKU？`,
      '产出类型不一致',
      {
        type: 'warning',
        confirmButtonText: `改为${nextLabel}并绑定`,
        cancelButtonText: '取消选择',
      },
    );
    if (!isLoadedIdentityCurrent(identity) || !canEdit.value) return false;
    return true;
  } catch (error) {
    if (error !== 'cancel' && error !== 'close') {
      console.error('[ensurePrimaryOutputKind] confirmation failed', error);
    }
    return false;
  }
}

async function selectOutputSku(processId: string, portId: string, skuId: string): Promise<void> {
  if (!canEdit.value) return;
  if (skuId === CREATE_SKU_SENTINEL) {
    const process = flowNodes.value.find((node) => node.id === processId);
    const data = process?.data as ProcessNodeData | undefined;
    const port = data?.ports.find((candidate) => candidate.id === portId);
    if (data && isPrimaryOutputPort(data, portId) && processOutputKind(data) === 'FINISHED_GOOD') {
      ElMessage.warning('成品出品工序不能现场创建半成品 SKU，请选择已有成品 SKU，或先到 SKU 管理创建成品');
      return;
    }
    skuBindingTarget.value = { processId, portId };
    skuForm.value = {
      name: port?.materialName || `${data?.processName || '工序'}后半成品`,
      unit: port?.unit || 'kg',
    };
    skuDialogVisible.value = true;
    return;
  }
  const option = await ensureSkuDetail(skuId);
  const kind = classifyOutputSkuCategory(option?.productCategory);
  if (!option || !kind) {
    ElMessage.error('所选 SKU 分类不能作为工序产出');
    return;
  }
  const process = flowNodes.value.find((node) => node.id === processId);
  const data = process?.data as ProcessNodeData | undefined;
  const requiresKindUpdate = Boolean(
    data
    && needsPrimaryOutputKindUpdate(
      processOutputKind(data),
      kind,
      isPrimaryOutputPort(data, portId),
    ),
  );
  if (requiresKindUpdate) {
    const compatible = await ensurePrimaryOutputKind(processId, portId, kind);
    if (compatible) bindOutputSku(processId, portId, option, { allowPrimaryKindChange: true });
    return;
  }
  bindOutputSku(processId, portId, option);
}

function bindOutputSku(
  processId: string,
  portId: string,
  option: SkuOption,
  bindOptions: { allowPrimaryKindChange?: boolean } = {},
): boolean {
  const kind = classifyOutputSkuCategory(option.productCategory);
  if (!kind) {
    ElMessage.error('所选 SKU 分类不能作为工序产出');
    return false;
  }
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process) return false;
  const data = process.data as ProcessNodeData & { kind: 'PROCESS' };
  const port = data.ports.find((candidate) => candidate.id === portId);
  const material = flowNodes.value.find((node) => node.id === port?.materialNodeId);
  if (!port || !material) return false;
  const primaryOutputPort = data.ports
    .filter((candidate) => candidate.direction === 'OUTPUT')
    .sort((left, right) => left.ordinal - right.ordinal)[0];
  const expectedKind = processOutputKind(data);
  if (
    needsPrimaryOutputKindUpdate(expectedKind, kind, primaryOutputPort?.id === port.id)
    && !bindOptions.allowPrimaryKindChange
  ) {
    ElMessage.error(`工序“${data.processName}”的主产出类型与所选 SKU 不一致，请先修改工序产出类型`);
    return false;
  }
  const nextUnit = workflowReportingUnit(kind, option.unit || port.unit);
  mutate(() => {
    Object.assign(port, {
      skuId: option.id,
      materialName: option.name,
      materialKind: kind,
      unit: nextUnit,
    });
    delete port.quantityMode;
    delete port.standardQuantity;
    delete port.conversionRefId;
    delete port.conversionVersion;
    if (primaryOutputPort?.id === port.id) {
      data.outputUnit = nextUnit;
    }
    // Vue Flow keeps the node-data reference used by the rendered Cell. Mutate that
    // reference so changing an output SKU refreshes the connected Cell immediately.
    Object.assign(material.data, {
      kind,
      name: option.name,
      skuId: option.id,
      skuCode: option.code || option.id,
      specification: option.specification,
      baseUnit: nextUnit,
      bound: true,
    });
  });
  clearPublishBindingError(material.id);
  return true;
}

function dataMaterialNodeId(processId: string, portId: string): string | undefined {
  const process = flowNodes.value.find((node) => node.id === processId);
  if (!process || process.data?.kind !== 'PROCESS') return undefined;
  return (process.data as ProcessNodeData).ports.find((port) => port.id === portId)?.materialNodeId;
}

function openQuickEditProcess(processNodeId: string): void {
  const node = flowNodes.value.find((candidate) => candidate.id === processNodeId);
  if (!node || node.data?.kind !== 'PROCESS') return;
  const data = node.data as ProcessNodeData;
  const master = workProcessOptions.value.find((option) => option.id === data.workProcessId);
  if (!master) {
    ElMessage.warning('未找到该工序主数据，请刷新后重试');
    return;
  }
  processEditNodeId.value = processNodeId;
  processEditForm.value = {
    processName: master.processName,
    processCategory: master.processCategory || '',
    defaultOutputMaterialKind: processOutputKind(data) ?? master.defaultOutputMaterialKind,
    needsInput: master.needsInput !== false,
  };
  processEditVisible.value = true;
}

async function saveQuickEditProcess(): Promise<void> {
  if (!canEdit.value) return;
  const accessGeneration = writeAccessGeneration;
  const identity = currentLoadedIdentity();
  const nodeId = processEditNodeId.value;
  const node = flowNodes.value.find((candidate) => candidate.id === nodeId);
  if (!identity || !node || node.data?.kind !== 'PROCESS' || processEditSaving.value) return;
  const form = processEditForm.value;
  if (!form.processName.trim() || !form.processCategory.trim()) {
    ElMessage.warning('请完整填写工序名称和类别');
    return;
  }
  if (!workProcessCategories.value.includes(form.processCategory.trim())) {
    ElMessage.warning('请选择有效的工序类别');
    return;
  }
  const data = node.data as ProcessNodeData;
  const master = workProcessOptions.value.find((option) => option.id === data.workProcessId);
  if (!master) {
    ElMessage.warning('未找到该工序主数据，请刷新后重试');
    return;
  }
  const nextProcessName = form.processName.trim();
  const nextProcessCategory = form.processCategory.trim();
  const masterFieldsChanged = nextProcessName !== master.processName
    || nextProcessCategory !== (master.processCategory || '')
    || form.needsInput !== (master.needsInput !== false);
  const currentOutputKind = processOutputKind(data);
  const nextOutputKind = form.defaultOutputMaterialKind;
  const incompatibleOutputPorts = currentOutputKind && currentOutputKind !== nextOutputKind
    ? data.ports.filter((port) => {
      if (port.direction !== 'OUTPUT') return false;
      const material = flowNodes.value.find((candidate) => candidate.id === port.materialNodeId);
      return material?.data?.kind === currentOutputKind;
    })
    : [];
  if (incompatibleOutputPorts.length > 0) {
    const currentLabel = currentOutputKind === 'FINISHED_GOOD' ? '成品' : '半成品';
    const nextLabel = nextOutputKind === 'FINISHED_GOOD' ? '成品' : '半成品';
    try {
      await ElMessageBox.confirm(
        `当前 Workflow 中该工序已有 ${incompatibleOutputPorts.length} 个${currentLabel}产出 Cell。确认修改后，这些 Cell 将改为${nextLabel}并解绑现有 ${currentLabel} SKU，需要重新选择兼容的 ${nextLabel} SKU。`,
        '确认修改产出类型',
        {
          type: 'warning',
          confirmButtonText: `修改并解绑 ${currentLabel} SKU`,
          cancelButtonText: '取消',
        },
      );
    } catch {
      return;
    }
    if (!isLoadedIdentityCurrent(identity) || !canEdit.value || accessGeneration !== writeAccessGeneration) return;
  }
  processEditSaving.value = true;
  try {
    let updated = master;
    if (masterFieldsChanged) {
      const response = await updateWorkProcess(identity.factoryId, data.workProcessId, {
        processName: nextProcessName,
        processCategory: nextProcessCategory,
        needsInput: form.needsInput,
      });
      if (!isLoadedIdentityCurrent(identity) || !canEdit.value || accessGeneration !== writeAccessGeneration) return;
      if (!response.success || !response.data) throw new Error(response.message || '工序修改失败');
      updated = response.data;
      workProcessOptions.value = workProcessOptions.value.map(
        (option) => option.id === updated.id ? updated : option,
      );
    }
    mutate(() => {
      data.processName = updated.processName;
      data.processCategory = updated.processCategory;
      const incompatiblePortIds = new Set(incompatibleOutputPorts.map((port) => port.id));
      data.ports.forEach((port) => {
        const material = flowNodes.value.find((candidate) => candidate.id === port.materialNodeId);
        if (incompatiblePortIds.has(port.id) && material) {
          const nextLabel = nextOutputKind === 'FINISHED_GOOD'
            ? `${updated.processName}成品`
            : `${updated.processName}后半成品`;
          delete port.skuId;
          delete port.conversionRefId;
          delete port.conversionVersion;
          Object.assign(port, {
            materialName: nextLabel,
            materialKind: nextOutputKind,
            unit: '',
          });
          delete port.quantityMode;
          delete port.standardQuantity;
          Object.assign(material.data, {
            kind: nextOutputKind,
            name: nextLabel,
            skuId: '',
            skuCode: nextOutputKind === 'FINISHED_GOOD' ? '待绑定成品 SKU' : '待选择或现场创建 SKU',
            specification: undefined,
            baseUnit: '',
            bound: false,
          });
        }
      });
    });
    if (processEditNodeId.value === nodeId) processEditVisible.value = false;
    ElMessage.success(masterFieldsChanged
      ? '工序信息及当前 Workflow 产出类型已更新'
      : '当前 Workflow 产出类型已更新');
  } catch (error) {
    if (!isLoadedIdentityCurrent(identity) || accessGeneration !== writeAccessGeneration) return;
    console.error('[ProductProcessWorkflow] quick edit process failed', error);
    ElMessage.error(error instanceof Error ? error.message : '工序修改失败');
  } finally {
    if (accessGeneration === writeAccessGeneration) processEditSaving.value = false;
  }
}

function openQuickEditSku(materialNodeId: string): void {
  const material = flowNodes.value.find((node) => node.id === materialNodeId);
  if (!material || !material.data?.skuId) return;
  quickEditNodeId.value = materialNodeId;
  quickEditSkuId.value = String(material.data.skuId);
  quickEditForm.value = {
    name: String(material.data.name || ''),
    unit: String(material.data.baseUnit || 'kg'),
  };
  quickEditVisible.value = true;
}

async function saveQuickEditSku(): Promise<void> {
  if (!canEdit.value || quickEditSaving.value) return;
  const identity = currentLoadedIdentity();
  if (!identity) return;
  const accessGeneration = writeAccessGeneration;
  const skuId = quickEditSkuId.value;
  const nodeId = quickEditNodeId.value;
  const name = quickEditForm.value.name.trim();
  const unit = quickEditForm.value.unit.trim();
  if (!name || !unit || !skuId) {
    ElMessage.warning('请填写 SKU 名称和基本单位');
    return;
  }
  quickEditSaving.value = true;
  try {
    const response = await put<SkuOption>(
      `/${identity.factoryId}/product-types/${skuId}`,
      { name, unit },
    );
    if (!isLoadedIdentityCurrent(identity) || !canEdit.value || accessGeneration !== writeAccessGeneration) return;
    if (!response.success) throw new Error(response.message || 'SKU 修改失败');
    const option = skuOptions.value.find((item) => item.id === skuId);
    if (option) Object.assign(option, { name, unit });
    const material = flowNodes.value.find((node) => node.id === nodeId);
    if (material) {
      mutate(() => {
        Object.assign(material.data, { name, baseUnit: unit });
        flowNodes.value.filter((node) => node.data?.kind === 'PROCESS').forEach((node) => {
          const data = node.data as ProcessNodeData;
          data.ports.forEach((port) => {
            if (port.materialNodeId === material.id) port.unit = unit;
          });
        });
      });
    }
    if (quickEditNodeId.value === nodeId && quickEditSkuId.value === skuId) quickEditVisible.value = false;
    ElMessage.success('SKU 主数据已更新；当前 Workflow 单位已同步，请核对后重新发布');
  } catch (error) {
    if (!isLoadedIdentityCurrent(identity) || accessGeneration !== writeAccessGeneration) return;
    console.error('[ProductProcessWorkflow] quick edit sku failed', error);
    ElMessage.error(error instanceof Error ? error.message : 'SKU 修改失败');
  } finally {
    if (accessGeneration === writeAccessGeneration) quickEditSaving.value = false;
  }
}

async function confirmCreateSku(): Promise<void> {
  const identity = currentLoadedIdentity();
  const bindingTarget = skuBindingTarget.value ? { ...skuBindingTarget.value } : null;
  if (!identity || !bindingTarget || !canEdit.value) return;
  const name = skuForm.value.name.trim();
  const unit = skuForm.value.unit.trim();
  if (!name) {
    ElMessage.warning('请填写半成品名称');
    return;
  }
  if (!unit) {
    ElMessage.warning('请选择或输入基本单位');
    return;
  }
  const duplicate = skuOptions.value.find((item) => item.name.trim() === name);
  if (duplicate) {
    ElMessage.info(`发现同名 SKU，已复用 ${duplicate.code || duplicate.id}`);
    if (bindOutputSku(bindingTarget.processId, bindingTarget.portId, duplicate)) {
      skuDialogVisible.value = false;
    }
    return;
  }
  const generation = ++createSkuGeneration;
  creatingSku.value = true;
  try {
    const response = await post<SkuOption>(`/${identity.factoryId}/product-types`, {
      name,
      unit,
      specification: null,
      productCategory: 'SEMI_FINISHED',
      isActive: true,
      notes: '在产品工序 Workflow 中现场创建',
    });
    if (!isCreateSkuOperationCurrent(generation, identity, bindingTarget)) return;
    if (!response.success || !response.data) {
      ElMessage.error(response.message || '半成品 SKU 创建失败');
      return;
    }
    skuOptions.value.unshift(response.data);
    bindOutputSku(bindingTarget.processId, bindingTarget.portId, response.data);
    skuDialogVisible.value = false;
    ElMessage.success('半成品 SKU 已创建并绑定');
  } catch (error) {
    if (!isCreateSkuOperationCurrent(generation, identity, bindingTarget)) return;
    console.error('[ProductProcessWorkflow] create sku failed', error);
    ElMessage.error('半成品 SKU 创建失败');
  } finally {
    if (generation === createSkuGeneration) {
      creatingSku.value = false;
    }
  }
}

function isCreateSkuOperationCurrent(
  generation: number,
  identity: WorkflowIdentity,
  bindingTarget: SkuBindingTarget,
): boolean {
  return generation === createSkuGeneration
    && isLoadedIdentityCurrent(identity)
    && skuBindingTarget.value?.processId === bindingTarget.processId
    && skuBindingTarget.value?.portId === bindingTarget.portId;
}

function refreshPortMaterialMetadata(): void {
  const materialById = new Map(flowNodes.value
    .filter((node) => node.data?.kind !== 'PROCESS')
    .map((node) => [node.id, node]));
  flowNodes.value.forEach((node) => {
    if (node.data?.kind !== 'PROCESS') return;
    const data = node.data as ProcessNodeData & { kind: 'PROCESS' };
    data.ports = data.ports.map((port) => {
      const material = port.materialNodeId ? materialById.get(port.materialNodeId) : undefined;
      const materialUnit = String(material?.data?.baseUnit || '').trim();
      return {
        ...port,
        materialName: String(material?.data?.name || port.materialName || ''),
        skuId: String(material?.data?.skuId || port.skuId || ''),
        materialKind: (material?.data?.kind || port.materialKind) as ProcessPort['materialKind'],
        unit: materialUnit || port.unit,
      };
    });
    const reconciled = reconcileProcessPortQuantities(data, unitCatalog.value);
    // Vue Flow can cache nested data references. Replacing data makes all connected Cell chips refresh now.
    node.data = {
      ...reconciled,
      kind: 'PROCESS',
      ports: [...reconciled.ports],
      conversionRule: { ...reconciled.conversionRule },
    };
  });
  flowNodes.value = [...flowNodes.value];
}

function flowEdge(source: string, sourceHandle: string, target: string, targetHandle: string): Edge {
  return {
    id: `edge:${source}:${sourceHandle}:${target}:${targetHandle}`,
    source,
    sourceHandle,
    target,
    targetHandle,
    markerEnd: MarkerType.ArrowClosed,
    style: { stroke: '#1b65a8', strokeWidth: 2 },
  };
}

function nextGraphIdSeed(): number {
  lastGraphIdSeed = Math.max(Date.now(), lastGraphIdSeed + 1);
  return lastGraphIdSeed;
}

/**
 * 自动布局 —— 只有用户**明确点击**它(和「适应画布」)才允许 fit(§10/§11)。
 * 按 owner group 的完整包围盒排间距: 只按 owner 自身高度排, 上方辅料会插进上一行、
 * 下方特殊产出会压住下一行。
 */
async function handleAutoLayout(): Promise<void> {
  if (!canEdit.value) return;
  remember();
  const laidOut = autoLayoutWorkflow(currentDefinition(), {
    fusedExtent: fusedExtentFor,
    // 有实测就用实测: estimatedNodeHeight 给工序算 ~390px 而真实 Cell 是 ~808px,
    // 只用估算式排完的图在真实页面上仍然会重叠(2026-09-01 本机实测 9 对)。
    measuredHeight: (nodeId: string) => measuredNodeSizes.value[nodeId]?.height,
  });
  hydrate(laidOut);
  dirty.value = true;
  await nextTick();
  await fitCanvas();
}

async function fitCanvas(): Promise<void> {
  await nextTick();
  await fitView({ padding: 0.16, duration: 300, maxZoom: 1.1 });
}

const completenessInput = computed(() => {
  const identity = currentLoadedIdentity();
  if (!identity || !props.canWrite || workflowSecretRestricted.value || previewingVersion.value !== null
      || loading.value || loadedCatalogFactoryId.value !== identity.factoryId || !loadedCatalogCanWrite.value) return null;
  const graph = currentDefinition();
  const key = JSON.stringify([identity, graph.nodes.map(({ id, kind, data }) => ({ id, kind, data })), graph.edges]);
  return { identity, graph, key };
});

function groupCompletenessIssues(
  issues: WorkflowCompletenessIssue[],
  graph: ProductProcessWorkflowDefinition,
): WorkflowCompletenessGroup[] {
  const nodes = new Map(graph.nodes.map((node) => [node.id, node]));
  const processes = graph.nodes.filter(node => node.kind === 'PROCESS');
  const names = new Map<string, number>();
  const processName = (node: ProductProcessWorkflowDefinition['nodes'][number]) => String(node.data.processName ?? '').trim();
  for (const process of processes) {
    const name = processName(process);
    names.set(name, (names.get(name) ?? 0) + 1);
  }
  const labels = new Map(processes.map((process, index) => {
    const name = processName(process);
    const label = name || workflowText('production.workflow_completeness.unnamed_process');
    return [process.id, (names.get(name) ?? 0) > 1
      ? workflowText('production.workflow_completeness.duplicate_process', { name: label, step: index + 1 })
      : label] as const;
  }));
  const groups = new Map<string, WorkflowCompletenessGroup>();
  for (const issue of issues) {
    const target = issue.nodeId ? nodes.get(issue.nodeId) : undefined;
    const processId = target?.kind === 'PROCESS' ? target.id : graph.edges
      .map((edge) => edge.target === target?.id ? edge.source : edge.source === target?.id ? edge.target : '')
      .find((id) => nodes.get(id)?.kind === 'PROCESS');
    const id = processId ?? '';
    const group = groups.get(id) ?? {
      id, label: labels.get(id) ?? workflowText('production.workflow_completeness.whole_graph'), issues: [],
    };
    group.issues.push(issue);
    groups.set(id, group);
  }
  return [...groups.values()];
}

const completenessGroups = computed(() => completenessInput.value
  ? groupCompletenessIssues(completenessIssues.value, completenessInput.value.graph) : []);

function cancelCompletenessRequest(): void {
  if (completenessTimer) clearTimeout(completenessTimer);
  completenessTimer = null;
  completenessRequest?.abort();
  completenessRequest = null;
}

async function refreshCompleteness(): Promise<WorkflowCompletenessIssue[] | null> {
  const input = completenessInput.value;
  if (!input) return null;
  cancelCompletenessRequest();
  const request = new AbortController();
  completenessRequest = request;
  completenessState.value = 'checking';
  try {
    const result = await checkProductProcessWorkflowCompleteness(
      input.identity.factoryId, input.identity.productTypeId, input.graph, request.signal,
    );
    if (request.signal.aborted || completenessInput.value?.key !== input.key) return null;
    if (!result.success || !Array.isArray(result.data)) throw new Error('Completeness check unavailable');
    completenessIssues.value = result.data;
    completenessState.value = 'ready';
    return result.data;
  } catch {
    if (!request.signal.aborted && completenessInput.value?.key === input.key) {
      completenessIssues.value = [];
      completenessState.value = 'failed';
    }
    return null;
  } finally {
    if (completenessRequest === request) completenessRequest = null;
  }
}

watch(() => completenessInput.value?.key, (key) => {
  cancelCompletenessRequest();
  completenessState.value = 'checking';
  if (!key) {
    completenessIssues.value = [];
    completenessOpen.value = false;
    return;
  }
  completenessTimer = setTimeout(() => { void refreshCompleteness(); }, 450);
}, { immediate: true });

async function locateCompletenessIssue(issue: WorkflowCompletenessIssue): Promise<void> {
  if (!issue.nodeId || !flowNodes.value.some((node) => node.id === issue.nodeId)) return;
  clearFocus();
  completenessTarget.value = issue;
  selectedNodeId.value = issue.nodeId;
  applyFocusClasses();
  locatingCompleteness = true;
  try {
    await nextTick();
    await fitView({ nodes: [issue.nodeId], padding: 0.5, duration: 350, maxZoom: 1.15 });
  } finally {
    locatingCompleteness = false;
  }
}

interface ConfirmedCompleteness {
  key: string;
  acknowledged: boolean;
}

async function confirmWorkflowCompleteness(action: 'save' | 'apply'): Promise<ConfirmedCompleteness | null> {
  const input = completenessInput.value;
  if (!input) return null;
  const issues = await refreshCompleteness();
  if (!sameCheckedGraph(input.key)) return null;
  if (issues?.length === 0) return { key: input.key, acknowledged: false };
  const groups = groupCompletenessIssues(issues ?? [], input.graph);
  const content = issues ? h('div', [
    h('p', workflowText('production.workflow_completeness.confirm_issues', { count: issues.length })),
    h('div', { style: { maxHeight: '45vh', overflow: 'auto' } }, [h(WorkflowCompletenessList, { groups })]),
  ]) : workflowText('production.workflow_completeness.confirm_failed');
  try {
    await ElMessageBox.confirm(content, action === 'apply' ? workflowText('production.workflow_apply.check_apply') : workflowText('production.workflow_apply.check_save'), {
      type: 'warning',
      confirmButtonText: action === 'apply' ? workflowText('production.workflow_apply.apply_anyway') : workflowText('production.workflow_apply.save_anyway'),
      cancelButtonText: workflowText('production.workflow_apply.revise'),
      autofocus: false,
      customClass: 'workflow-completeness-confirm',
    });
  } catch {
    if (completenessInput.value?.key === input.key) {
      pausedAutoSaveGraphKey = input.key;
      completenessOpen.value = true;
    }
    return null;
  }
  return sameCheckedGraph(input.key) ? { key: input.key, acknowledged: issues !== null } : null;
}

function sameCheckedGraph(key: string): boolean {
  const current = completenessInput.value;
  if (current?.key === key) return true;
  if (current) ElMessage.warning(workflowText('production.workflow_apply.graph_changed'));
  return false;
}

async function saveDraftWithCompleteness(): Promise<void> {
  if (!canEdit.value || manualCompletenessInProgress.value || saving.value) return;
  manualCompletenessInProgress.value = true;
  try {
    await withAutoSaveBarrier(async () => {
      const decision = await confirmWorkflowCompleteness('save');
      if (!decision || !sameCheckedGraph(decision.key)) return;
      pausedAutoSaveGraphKey = null;
      await saveDraft({ completenessAcknowledged: decision.acknowledged });
    });
  } finally {
    manualCompletenessInProgress.value = false;
  }
}

async function saveDraft(options: {
  silent?: boolean; preserveHistory?: boolean; completenessAcknowledged?: boolean;
} = {}): Promise<boolean> {
  const identity = currentLoadedIdentity();
  if (!identity || !canEdit.value) return false;
  const nextDefinition = await reconcileForPersistence(identity, !options.silent);
  if (!nextDefinition) return false;
  const errors = validateWorkflow(nextDefinition, 'draft');
  if (errors.length > 0) {
    // 自动保存(silent)时不弹错——用户可能正编到一半暂时非法, 等下次改动再存
    if (!options.silent) ElMessage.error(errors[0].message);
    return false;
  }
  const generation = ++saveGeneration;
  const seqAtRequest = editSeq;   // 记录发请求时的本地改动序号, 用于检测 PUT 往返期间是否又改了
  saving.value = true;
  try {
    const response = await saveProductProcessWorkflowDraft(
      identity.factoryId,
      identity.productTypeId,
      options.completenessAcknowledged ? { ...nextDefinition, completenessAcknowledged: true } : nextDefinition,
    );
    if (generation !== saveGeneration || !isLoadedIdentityCurrent(identity)) return false;
    if (!response.success || !response.data) {
      ElMessage.error(response.message || workflowText('production.workflow_apply.save_failed'));
      return false;
    }
    if (!definitionMatchesIdentity(response.data, identity)) return false;
    if (editSeq !== seqAtRequest) {
      // #11 fix: PUT 往返期间用户又改了 → 绝不 hydrate 覆盖 (会丢新编辑)。只把服务端 envelope
      // (lockVersion/id/version) 更新到 definition 供下次保存, 本地节点保留, dirty 保持 true, 重排补存。
      definition.value = toPlainWorkflowValue(response.data);
      if (!options.silent) {
        ElMessage.success(response.data.autoForked
          ? workflowText('production.workflow_apply.saved_fork', { version: response.data.forkedFromVersion ?? '?' })
          : workflowText('production.workflow_apply.saved'));
      }
      scheduleAutoSave();
      return true;
    }
    hydrate(response.data);
    dirty.value = false;
    // 自动保存保留撤销历史 (否则每 2-3s 自动存就把撤销栈清空了)
    if (!options.preserveHistory) {
      history.value = [];
    }
    if (!options.silent) {
      ElMessage.success(response.data.autoForked
        ? workflowText('production.workflow_apply.saved_fork', { version: response.data.forkedFromVersion ?? '?' })
        : workflowText('production.workflow_apply.saved'));
    }
    return true;
  } catch (error) {
    if (generation !== saveGeneration || !isLoadedIdentityCurrent(identity)) return false;
    if (isWorkflowConflict(error)) {
      await recoverWorkflowConflict(identity);
      return false;
    }
    console.error('[ProductProcessWorkflow] save failed', error);
    return false;
  } finally {
    if (generation === saveGeneration) {
      saving.value = false;
    }
  }
}

function createWorkflowPublishIdempotencyKey(): string {
  const cryptoApi = globalThis.crypto;
  if (typeof cryptoApi?.randomUUID === 'function') {
    return cryptoApi.randomUUID();
  }
  const entropy = new Uint32Array(4);
  cryptoApi?.getRandomValues?.(entropy);
  return `workflow-${Date.now()}-${Array.from(entropy).join('-')}`;
}

async function publishWorkflow(): Promise<void> {
  const identity = currentLoadedIdentity();
  if (!identity || !canEdit.value || manualCompletenessInProgress.value || publishConfirming.value || publishing.value) return;
  if (currentDefinitionIsEnabled.value && !dirty.value) {
    ElMessage.info(workflowText('production.workflow_apply.enabled', { version: definition.value?.version }));
    return;
  }
  if (definition.value?.status === 'PUBLISHED' && !dirty.value) {
    ElMessage.info(workflowText('production.workflow_apply.published', { version: definition.value.version }));
    return;
  }
  if (definition.value && definition.value.status !== 'DRAFT' && !dirty.value) {
    ElMessage.info(workflowText('production.workflow_apply.nothing_to_apply'));
    return;
  }
  manualCompletenessInProgress.value = true;
  try {
    await withAutoSaveBarrier(async () => {
      if (!(await waitForWorkflowSave())) {
        ElMessage.warning(workflowText('production.workflow_apply.autosave_pending'));
        return;
      }
      const decision = await confirmWorkflowCompleteness('apply');
      if (!decision || !isLoadedIdentityCurrent(identity)) return;
      await publishCheckedWorkflow(identity, decision);
    });
  } finally {
    manualCompletenessInProgress.value = false;
  }
}

async function publishCheckedWorkflow(identity: WorkflowIdentity, decision: ConfirmedCompleteness): Promise<void> {
  // ⛔ 这里刻意**没有**回料门禁(owner 2026-09-01 裁定): 回料是可选能力,
  // 「配了回料但还没配回投目标」不许拦住整张工艺图的发布 —— 那是本末倒置。
  // 状态在回料 Cell 上可见即可, 见 WorkflowMaterialNode 的 rework-config 区块。
  // 缺口 20: AI 留给人补的项(CCP 限值/单位、说不清的份额与回料比例)补齐前不能发布。
  // 后端发布闸是真闸; 这里只是提前、逐项告诉人缺什么, 不必等一次 409。
  const pendingItems = listPendingItems(currentDefinition().nodes);
  if (pendingItems.length > 0) {
    ElMessage({
      type: 'error',
      duration: 0,
      showClose: true,
      message: workflowText('production.workflow_apply.pending_items', { count: pendingItems.length, items: pendingItems.map((item) => item.text).join(workflowText('production.workflow_apply.pending_item_separator')) }),
    });
    return;
  }
  if (!(await confirmSeasoningAbsence(identity)) || !sameCheckedGraph(decision.key)) return;
  pausedAutoSaveGraphKey = null;
  await publishWorkflowUnderBarrier(identity, decision.acknowledged);
}

/**
 * 成品没配辅料时提示一声 —— 2026-08-25 owner 裁定：
 * 辅料一律**选填**，但发布前要问一句「确定不配吗」，确认后照常发布。
 *
 * ⛔ fail-open：读不到就绪报告时**直接放行**。它是提示不是闸，
 * 不该因为一次网络抖动把发布挡住（真正拦人的项由后端 409 负责）。
 *
 * @returns `true` = 继续发布；`false` = 用户点了取消
 */
async function confirmSeasoningAbsence(identity: WorkflowIdentity): Promise<boolean> {
  let warning: ReturnType<typeof seasoningAbsenceWarning> = null;
  try {
    const response = await getProductConfigurationReadiness(
      identity.factoryId,
      identity.productTypeId,
    );
    // 与本文件其它调用同一取法: ApiResponse 外壳 → .data。
    // 取不到就当没提示放行(fail-open), 不在这里报错打断发布。
    warning = seasoningAbsenceWarning(response?.data?.issues);
  } catch {
    return true;   // 读不到就放行, 见上面的 fail-open
  }
  if (!warning) return true;
  try {
    await ElMessageBox.confirm(workflowText('production.workflow_apply.auxiliary_absent_body'), workflowText('production.workflow_apply.auxiliary_absent'), {
      confirmButtonText: workflowText('production.workflow_apply.continue_publish'),
      cancelButtonText: workflowText('production.workflow_apply.configure_auxiliary'),
      type: 'warning',
    });
    return true;
  } catch {
    return false;   // 用户选择去配置
  }
}

async function publishWorkflowUnderBarrier(
  initialIdentity: WorkflowIdentity, completenessAcknowledged: boolean,
): Promise<void> {
  let identity = initialIdentity;
  if (!(await reconcileForPersistence(identity, true))) return;
  if ((dirty.value || unsavedNewDefinition.value) && !(await saveDraft())) return;
  identity = currentLoadedIdentity();
  if (!identity || !canEdit.value) return;
  if (!definition.value?.lockVersion && definition.value?.lockVersion !== 0) {
    ElMessage.warning(workflowText('production.workflow_apply.save_first'));
    return;
  }
  const errors = validateWorkflow(currentDefinition(), 'publish');
  if (errors.length > 0) {
    await markPublishBindingErrors(errors);
    void ElMessageBox.alert(errors.slice(0, 8).map((error) => `• ${error.message}`).join('\n'), workflowText('production.workflow_apply.checks_failed'), {
      type: 'warning',
    });
    return;
  }
  clearPublishBindingErrors();
  // definition.value is the last server-confirmed saved envelope. flowNodes may contain
  // catalog-only display enrichment, so it must not be used to detect an authoritative
  // server graph change.
  const definitionBeforePreflight = toPlainWorkflowValue(definition.value);
  const generation = ++publishGeneration;
  publishing.value = true;
  try {
    // 发布前检查必须在最后一次草稿保存之后重新读取；旧的 BOM 展示状态不参与写入门禁。
    const preflightResponse = await getWorkflowBomSyncPreflight(
      identity.factoryId,
      identity.productTypeId,
    );
    if (generation !== publishGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (!preflightResponse.success || !preflightResponse.data) {
      ElMessage.error(preflightResponse.message || workflowText('production.workflow_apply.preflight_failed'));
      return;
    }
    const freshPreflight = preflightResponse.data;
    workflowBomSyncPreflight.value = freshPreflight;
    if (!canPublishWorkflowWithBomSync(freshPreflight)) {
      ElMessage.warning(workflowText('production.workflow_apply.preflight_blocked'));
      return;
    }

    // 预检允许修复未被任何 BOM 固定的旧草稿修订。修复会产生新的 revision/hash
    // 并推进 optimistic lock，因此发布命令必须重新读取权威身份。图内容若被其他人
    // 同时修改，则只加载新内容并停止，绝不能拿旧画布去发布新 revision。
    const refreshedResponse = await getProductProcessWorkflow(
      identity.factoryId,
      identity.productTypeId,
    );
    if (generation !== publishGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (!refreshedResponse.success || !refreshedResponse.data
      || !definitionMatchesIdentity(refreshedResponse.data, identity)) {
      ElMessage.error(refreshedResponse.message || workflowText('production.workflow_apply.revision_refresh_failed'));
      return;
    }
    if (!samePersistedWorkflowGraph(
      definitionBeforePreflight,
      refreshedResponse.data,
    )) {
      hydrate(refreshedResponse.data);
      dirty.value = false;
      ElMessage.warning(workflowText('production.workflow_apply.preflight_graph_changed'));
      return;
    }
    const inputSelectionMigrated = hydrate(refreshedResponse.data);
    dirty.value = inputSelectionMigrated;
    if (inputSelectionMigrated) {
      ElMessage.warning(workflowText('production.workflow_apply.input_slots_unsaved'));
      return;
    }
    if (freshPreflight.targetWorkflowRevisionId !== null
      && freshPreflight.targetWorkflowRevisionId !== definition.value?.revisionId) {
      ElMessage.warning(workflowText('production.workflow_apply.revision_changed'));
      return;
    }
    const lockVersion = definition.value?.lockVersion;
    if (definition.value?.status !== 'DRAFT'
      || lockVersion === undefined
      || lockVersion === null) {
      ElMessage.warning(workflowText('production.workflow_apply.draft_state_changed'));
      return;
    }

    publishConfirming.value = true;
    try {
      const confirmMessage = freshPreflight.classification === 'AUTO_MIGRATABLE'
        ? workflowText('production.workflow_apply.sync_bom_body')
        : workflowText('production.workflow_apply.sync_workflow_body');
      await ElMessageBox.confirm(
        confirmMessage,
        workflowText('production.workflow_apply.sync_publish'),
        {
          type: 'warning',
          confirmButtonText: workflowText('production.workflow_apply.confirm_sync_publish'),
          cancelButtonText: workflowText('common.action.cancel'),
          customStyle: { '--el-messagebox-width': 'min(520px, calc(100vw - 32px))' },
        },
      );
    } catch {
      return;
    } finally {
      publishConfirming.value = false;
    }
    if (generation !== publishGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (definition.value?.lockVersion !== lockVersion || dirty.value) {
      ElMessage.warning(workflowText('production.workflow_apply.confirmation_stale'));
      return;
    }

    previousPublishCommand = resolveWorkflowPublishCommand(
      previousPublishCommand,
      {
        factoryId: identity.factoryId,
        productTypeId: identity.productTypeId,
        lockVersion,
        revisionId: definition.value.revisionId ?? null,
        revisionHash: definition.value.revisionHash ?? null,
        definitionVersion: definition.value.version,
      },
      createWorkflowPublishIdempotencyKey,
    );
    const response = await executeWorkflowPublishMutation(
      freshPreflight,
      () => publishAndActivateProductProcessWorkflow(
        identity.factoryId,
        identity.productTypeId,
        completenessAcknowledged
          ? { ...previousPublishCommand!.request, completenessAcknowledged: true }
          : previousPublishCommand!.request,
      ),
    );
    if (!response) return;
    if (generation !== publishGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (!response.success || !response.data) {
      ElMessage.error(response.message || workflowText('production.workflow_apply.sync_publish_failed'));
      return;
    }
    workflowBomSyncPreflight.value = response.data.bomSync;
    if (!canPublishWorkflowWithBomSync(response.data.bomSync)) {
      ElMessage.warning(workflowText('production.workflow_apply.recheck_blocked'));
      return;
    }
    const publishedWorkflow = response.data.workflow;
    const publishedActivation = response.data.activation;
    if (!publishedWorkflow
      || !publishedActivation
      || !definitionMatchesIdentity(publishedWorkflow, identity)
      || !activationMatchesIdentity(publishedActivation, identity)) {
      ElMessage.error(workflowText('production.workflow_apply.sync_response_incomplete'));
      return;
    }
    hydrate(publishedWorkflow);
    activation.value = publishedActivation;
    clearPublishBindingErrors();
    unitReviewPending.value = false;
    dirty.value = false;
    await loadProductBom({ force: true });
    const planRebind = response.data.planRebind;
    const appliedMessage = planRebind?.reboundPlanCount
      ? workflowText('production.workflow_apply.plans_updated', { count: planRebind.reboundPlanCount })
      : '';
    const historyMessage = planRebind?.preservedStartedPlanCount
      ? workflowText('production.workflow_apply.plans_preserved', { count: planRebind.preservedStartedPlanCount })
      : '';
    ElMessage.success(response.data.replayed
      ? workflowText('production.workflow_apply.replay_confirmed')
      : workflowText('production.workflow_apply.applied_success', { updated: appliedMessage, preserved: historyMessage }));
  } catch (error) {
    if (generation !== publishGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (isWorkflowConflict(error)) {
      await recoverWorkflowConflict(identity);
      return;
    }
    if (isWorkflowBomSyncRace(error)) {
      try {
        const refreshed = await getWorkflowBomSyncPreflight(
          identity.factoryId,
          identity.productTypeId,
        );
        if (generation !== publishGeneration || !isLoadedIdentityCurrent(identity)) return;
        if (refreshed.success && refreshed.data) {
          workflowBomSyncPreflight.value = refreshed.data;
          // 最新逐项结果由页面常驻 alert 展示；不叠加第二条瞬时 toast，也绝不自动重试写入。
          return;
        }
      } catch (refreshError) {
        console.error('[ProductProcessWorkflow] preflight refresh after publish race failed', refreshError);
      }
    }
    console.error('[ProductProcessWorkflow] atomic publish failed', error);
    ElMessage.error(workflowText('production.workflow_apply.sync_retry'));
  } finally {
    if (generation === publishGeneration) {
      publishing.value = false;
    }
  }
}

async function activateWorkflow(): Promise<void> {
  const identity = currentLoadedIdentity();
  const workflowId = definition.value?.id;
  if (!identity || !canEdit.value || definition.value?.status !== 'PUBLISHED' || !workflowId) return;
  try {
    await ElMessageBox.confirm(
      workflowText('production.workflow_apply.activate_body'),
      workflowText('production.workflow_apply.activate'),
      {
        type: 'warning',
        confirmButtonText: workflowText('production.workflow_apply.confirm_activate'),
        cancelButtonText: workflowText('common.action.cancel'),
      },
    );
  } catch {
    return;
  }
  if (!isLoadedIdentityCurrent(identity)) return;
  const generation = ++activationMutationGeneration;
  activationChanging.value = true;
  try {
    const response = await activateProductProcessWorkflow(identity.factoryId, workflowId);
    if (generation !== activationMutationGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (!response.success || !response.data
      || !activationMatchesIdentity(response.data, identity)) return;
    activation.value = response.data;
    ElMessage.success(workflowText('production.workflow_apply.activated', { version: response.data.activeDefinitionVersion }));
  } catch (error) {
    if (generation === activationMutationGeneration && isLoadedIdentityCurrent(identity)) {
      console.error('[ProductProcessWorkflow] activation failed', error);
    }
  } finally {
    if (generation === activationMutationGeneration) activationChanging.value = false;
  }
}

async function deactivateWorkflow(): Promise<void> {
  const identity = currentLoadedIdentity();
  const current = activation.value;
  if (!identity || !canEdit.value || !current?.enabled) return;
  try {
    await ElMessageBox.confirm(
      workflowText('production.workflow_apply.deactivate_body'),
      workflowText('production.workflow_apply.deactivate'),
      {
        type: 'warning',
        confirmButtonText: workflowText('production.workflow_apply.confirm_deactivate'),
        cancelButtonText: workflowText('common.action.cancel'),
      },
    );
  } catch {
    return;
  }
  if (!isLoadedIdentityCurrent(identity)) return;
  const generation = ++activationMutationGeneration;
  activationChanging.value = true;
  try {
    const response = await deactivateProductProcessWorkflow(
      identity.factoryId,
      identity.productTypeId,
      current.lockVersion,
    );
    if (generation !== activationMutationGeneration || !isLoadedIdentityCurrent(identity)) return;
    if (!response.success || !response.data
      || !activationMatchesIdentity(response.data, identity)) return;
    activation.value = response.data;
    ElMessage.success(workflowText('production.workflow_apply.deactivated'));
  } catch (error) {
    if (generation === activationMutationGeneration && isLoadedIdentityCurrent(identity)) {
      console.error('[ProductProcessWorkflow] deactivation failed', error);
      // Rich business 409 is already shown by request.ts; only add a local message for
      // transport/unclassified failures to avoid duplicate toasts.
      if (!workflowErrorCode(error)) {
        ElMessage.error(workflowErrorMessage(error, workflowText('production.workflow_apply.deactivate_failed')));
      }
    }
  } finally {
    if (generation === activationMutationGeneration) activationChanging.value = false;
  }
}

function workflowErrorCode(error: unknown): string | null {
  if (!error || typeof error !== 'object') return null;
  const candidate = error as {
    actionHint?: unknown;
    code?: unknown;
    errorCode?: unknown;
    status?: unknown;
    response?: {
      data?: { actionHint?: unknown; code?: unknown; errorCode?: unknown };
      status?: unknown;
    };
  };
  if (Number(candidate.status ?? candidate.response?.status) !== 409) return null;
  const responseData = candidate.response?.data;
  const errorCode = candidate.errorCode
    ?? candidate.code
    ?? responseData?.errorCode
    ?? responseData?.code;
  return typeof errorCode === 'string' ? errorCode : null;
}

function workflowErrorMessage(error: unknown, fallback: string): string {
  if (!error || typeof error !== 'object') return fallback;
  const candidate = error as {
    message?: unknown;
    data?: { message?: unknown };
    actionHint?: unknown;
    response?: { data?: { message?: unknown; actionHint?: unknown; data?: { message?: unknown } } };
  };
  const responseData = candidate.response?.data;
  // Prefer the backend's 409 envelope over Axios' generic error message. Some
  // gateways wrap that envelope once more in response.data.data.
  const message = responseData?.message
    ?? responseData?.data?.message
    ?? candidate.data?.message
    ?? candidate.message;
  const hint = candidate.actionHint
    ?? responseData?.actionHint;
  if (typeof message === 'string' && message.trim()) {
    return typeof hint === 'string' && hint.trim()
      ? `${message}（${hint}）`
      : message;
  }
  return fallback;
}

function isWorkflowConflict(error: unknown): boolean {
  const errorCode = workflowErrorCode(error);
  return errorCode === 'PRODUCT_PROCESS_WORKFLOW_CONFLICT'
    || errorCode === 'OPTIMISTIC_LOCK_CONFLICT';
}

function isWorkflowBomSyncRace(error: unknown): boolean {
  const errorCode = workflowErrorCode(error);
  return Boolean(errorCode && (
    errorCode.startsWith('WORKFLOW_BOM_SYNC_')
    || errorCode.startsWith('BOM_WORKFLOW_')
    || errorCode === 'WORKFLOW_ACTIVE_BOM_REVISION_MISMATCH'
    || errorCode === 'WORKFLOW_ACTIVE_BOM_FAMILY_INCOMPLETE'
    // 阶段 3-3 起后端不再产出 WORKFLOW_ACTIVE_BOM_REQUIRED, 该分支已删。
  ));
}

async function recoverWorkflowConflict(
  identity: WorkflowIdentity,
): Promise<void> {
  try {
    await ElMessageBox.confirm(
      workflowText('production.workflow_apply.conflict_body'),
      workflowText('production.workflow_apply.conflict'),
      {
        type: 'warning',
        confirmButtonText: workflowText('production.workflow_apply.reload_latest'),
        cancelButtonText: workflowText('production.workflow_apply.copy_draft'),
        distinguishCancelAndClose: true,
        closeOnClickModal: false,
      },
    );
    if (!isLoadedIdentityCurrent(identity)) return;
    await reloadLatestDefinition(identity);
  } catch (action) {
    if (action !== 'cancel') return;
    if (!isLoadedIdentityCurrent(identity)) return;
    try {
      await navigator.clipboard.writeText(JSON.stringify(currentDefinition(), null, 2));
      ElMessage.success(workflowText('production.workflow_apply.copied'));
    } catch (error) {
      console.error('[ProductProcessWorkflow] copy conflict draft failed', error);
      ElMessage.error(workflowText('production.workflow_apply.copy_failed'));
    }
  }
}

async function reloadLatestDefinition(identity: WorkflowIdentity): Promise<void> {
  const generation = ++loadGeneration;
  loading.value = true;
  try {
    const response = await getProductProcessWorkflow(identity.factoryId, identity.productTypeId);
    if (!isCurrentLoad(generation, identity)) return;
    if (!response.success || !response.data) {
      throw new Error(response.message || 'Latest workflow definition is unavailable');
    }
    if (!definitionMatchesIdentity(response.data, identity)) {
      throw new Error('Latest workflow definition identity does not match the requested product');
    }
    hydrate(response.data);
    loadedDefinitionIdentity.value = identity;
    dirty.value = false;
    history.value = [];
    await nextTick();
    if (!isCurrentLoad(generation, identity)) return;
    await setViewport(response.data.viewport);
    ElMessage.success(workflowText('production.workflow_apply.reloaded'));
  } catch (error) {
    if (!isCurrentLoad(generation, identity)) return;
    console.error('[ProductProcessWorkflow] conflict reload failed', error);
    ElMessage.error(workflowText('production.workflow_apply.reload_failed'));
  } finally {
    if (isCurrentLoad(generation, identity)) {
      loading.value = false;
    }
  }
}

async function previewWorkflowSpec(spec: unknown): Promise<WorkflowAiPreview> {
  if (!currentLoadedIdentity() || !canApplyAiDraft.value) return { ok: false, message: '当前画布尚未加载或不可编辑，未应用配置。' };
  const identity = currentLoadedIdentity()!;
  const before = currentDefinition();
  const key = `${identity.factoryId}:${identity.productTypeId}:${workflowAiStableJson(spec)}:${workflowAiStableJson(before)}`;
  const cached = preparedAiDefinitions.get(key);
  if (cached) {
    const cachedPreview = previewWorkflowAiDefinitions(before, cached);
    return cachedPreview.ok ? { ...cachedPreview, warnings: [...(preparedAiWarnings.get(key) || [])] } : cachedPreview;
  }
  workflowAiRejectionWarnings.value = [];
  const compiled = await compileWorkflowSpec(spec as WorkflowSpec, identity, true);
  if (!compiled) return { ok: false, message: '当前规格包含尚未匹配的工序，应用前无法完整编译差异。' };
  preparedAiDefinitions.set(key, compiled);
  preparedAiWarnings.set(key, [...workflowAiRejectionWarnings.value]);
  const preview = previewWorkflowAiDefinitions(before, compiled);
  return preview.ok ? { ...preview, warnings: [...workflowAiRejectionWarnings.value] } : preview;
}

interface WorkflowSpecApplyResult {
  status: 'applied' | 'review' | 'aborted';
  preview?: WorkflowAiPreview;
}

async function applyWorkflowAIDraft(
  payload: Record<string, unknown>,
  sourceIdentity?: WorkflowIdentity,
): Promise<WorkflowSpecApplyResult | void> {
  // ⛔ 这里以前是一条裸 return, 4 种原因("没有 sourceIdentity / 画布没加载完 /
  // 画布是另一个产品 / 没有写权限")全部静默退出 —— 客户看到的就是「AI 改完我也看不到区别」。
  const target = resolveAiDraftTarget(sourceIdentity);
  if (!target.ok) {
    // sticky: 这是一次「你点了但什么都没发生」的解释, 3 秒消失等于没说。
    ElMessage.warning({ message: target.reason, duration: 0, showClose: true });
    return { status: 'aborted' };
  }
  const { identity } = target;
  // 长久方案: AI 返回「语义规格」时走确定性编译器建图 (弃补丁)。旧的 patch 路径保留兜底。
  // ⚠️ 这条 return 是**交棒**不是失败 —— compileWorkflowSpec 自己负责所有提示,
  // 并且同样被 aiDraftNeverFailsSilently 那道闸盯着。
  if (payload.spec && typeof payload.spec === 'object') {
    const before = currentDefinition();
    const key = `${identity.factoryId}:${identity.productTypeId}:${workflowAiStableJson(payload.spec)}:${workflowAiStableJson(before)}`;
    const prepared = preparedAiDefinitions.get(key);
    if (prepared) {
      const hasPendingCatalogProcess = prepared.nodes.some((node) => (
        node.kind === 'PROCESS'
        && String((node.data as ProcessNodeData).workProcessId || '').startsWith('__pending__:')
      ));
      if (hasPendingCatalogProcess) {
        // Preserve the original apply-time catalog creation and mutation path;
        // it already creates the real process, records history, and lays out
        // the graph. Preview only supplied a read-only placeholder plan.
        const reviewed = previewWorkflowAiDefinitions(before, prepared);
        const materialized = await compileWorkflowSpec(payload.spec as WorkflowSpec, identity, false, false);
        if (!materialized || !isLoadedIdentityCurrent(identity) || !canApplyAiDraft.value) return { status: 'aborted' };
        const actual = previewWorkflowAiDefinitions(before, materialized);
        if (reviewed.ok && actual.ok && reviewed.revision !== actual.revision) {
          ElMessage.warning({
            message: '工序目录创建后方案发生变化，画布保持原样，请重新审核。',
            duration: 0,
            showClose: true,
          });
          // Promote the materialized, catalog-backed plan so the refreshed
          // confirmation is stable and the next click consumes it directly.
          preparedAiDefinitions.set(key, materialized);
          preparedAiWarnings.set(key, [...workflowAiRejectionWarnings.value]);
          return { status: 'review', preview: actual.ok
            ? { ...actual, warnings: [...workflowAiRejectionWarnings.value] }
            : actual };
        }
        return (await applyPreparedWorkflowDefinition(materialized, identity))
          ? { status: 'applied' } : { status: 'aborted' };
      }
      const applied = prepared;
      if (!applied) return { status: 'aborted' };
      if (!isLoadedIdentityCurrent(identity) || !canApplyAiDraft.value) {
        ElMessage.warning({
          message: '确认之后画布已经切换或变为不可编辑，本次 Workflow 没有应用，草稿保持原样。',
          duration: 0,
          showClose: true,
        });
        return { status: 'aborted' };
      }
      return (await applyPreparedWorkflowDefinition(applied, identity))
        ? { status: 'applied' } : { status: 'aborted' };
    } else {
      // BP-38: 也走「编译出定义 → 保留现有字段 → 应用」, 不再由编译器直接覆写画布。
      const compiled = await compileWorkflowSpec(payload.spec as WorkflowSpec, identity, false, false);
      if (!compiled) return { status: 'aborted' };
      return (await applyPreparedWorkflowDefinition(compiled, identity))
        ? { status: 'applied' } : { status: 'aborted' };
    }
  }
  if (!Array.isArray(payload.patches)) {
    ElMessage.warning('AI 没有返回合法的 Workflow 描述');
    return { status: 'aborted' };
  }
  const proposed = applyWorkflowPatches(currentDefinition(), payload.patches);
  if (proposed.errors.length > 0) {
    ElMessage.warning(proposed.errors[0]);
    return { status: 'aborted' };
  }
  if (proposed.summary.length === 0) {
    ElMessage.warning('AI 补丁均未通过安全校验，未修改本地草稿');
    return { status: 'aborted' };
  }
  try {
    await ElMessageBox.confirm(
      proposed.summary.map((item) => `• ${item}`).join('\n'),
      '审核 Workflow AI 补丁',
      { type: 'warning', confirmButtonText: '应用到草稿' },
    );
  } catch {
    return { status: 'aborted' };
  }
  // ⛔ 也曾是裸 return —— 而这一条最伤: 用户**已经**在确认框里点了「应用到草稿」,
  // 然后什么都没发生。画布在确认框打开期间被切走 / 权限被回收都会走到这里。
  if (!isLoadedIdentityCurrent(identity) || !canApplyAiDraft.value) {
    ElMessage.warning({
      message: '确认之后画布已经切换或变为不可编辑，本次补丁没有应用，草稿保持原样。请切回原产品重试。',
      duration: 0,
      showClose: true,
    });
    return { status: 'aborted' };
  }
  remember();
  hydrate(proposed.definition);
  dirty.value = true;
  await fitCanvas();
  return { status: 'applied' };
}

/** Consume the exact definition reviewed by the panel while preserving the normal edit/save bookkeeping. */
async function applyPreparedWorkflowDefinition(
  applied: ProductProcessWorkflowDefinition,
  identity: WorkflowIdentity,
): Promise<boolean> {
  if (!isLoadedIdentityCurrent(identity) || !canApplyAiDraft.value) {
    ElMessage.warning({
      message: '确认之后画布已经切换或变为不可编辑，本次 Workflow 没有应用，草稿保持原样。',
      duration: 0,
      showClose: true,
    });
    return false;
  }
  remember();
  hydrate(applied);
  editSeq += 1;
  workflowBomSyncPreflight.value = null;
  dirty.value = true;
  scheduleAutoSave();
  void fitCanvas();
  return true;
}

interface WorkflowSpecOutput {
  kind?: string;
  name?: string;
  unit?: string;
  byproduct?: boolean;
  rework?: boolean;
  /** Fixed output cost share (%), only when the step explicitly uses FIXED_RATIO. */
  fixedCostShare?: number | null;
}
/** 缺口 20: 副产与回料互斥(同一个产出不能既是副产又是回料); 两个都标时按回料。 */
function outputFlags(output: WorkflowSpecOutput | undefined): { isByproduct?: true; isRework?: true } {
  if (output?.rework === true) return { isRework: true };
  if (output?.byproduct === true) return { isByproduct: true };
  return {};
}
/** 一味调料/辅料投入。与补丁路的 materialBinding 同形状, 同一套约束。 */
interface WorkflowSpecSeasoning {
  name?: string;
  dosagePerKgG?: number;
  subsequentPotRatio?: number;
}
// #4 合流 (N→1): inputs = 本步除主链上游外**额外**投入的原料名 (混批/拼装). 每个建一个 RAW cell + INPUT 端口。
interface WorkflowSpecStep {
  process?: string;
  processCategory?: string;
  inputs?: string[];
  outputs?: WorkflowSpecOutput[];
  /** Omitted/WEIGHT keeps the existing reported-weight allocation behavior. */
  costAllocationMethod?: 'WEIGHT' | 'FIXED_RATIO';
  seasonings?: WorkflowSpecSeasoning[];
  injectionAmount?: number;
  /** 主料份额: 按投入原料名给相对份额(%), 写到 INPUT 端口的 inputShareRatio。 */
  inputShares?: Array<{ name?: string; percent?: number | null }>;
  /** 本工序接收哪些回料(按回料产出名)、各按多少 % 投; 写到本工序 reworkPolicy。 */
  reworkSources?: Array<{ output?: string; inputRatioPercent?: number | null }>;
  /** 本工序的 CCP 控制点; AI 没说的限值/单位保持空 = 待确认。 */
  ccps?: unknown;
  /** 本工序的工艺标准参数(油温范围等); 没说清的数值/单位保持空 = 待确认, 发布时才写进工序标准参数。 */
  processParams?: unknown;
}
interface WorkflowSpec { rawMaterials?: string[]; steps?: WorkflowSpecStep[] }

/** Same load-time metadata projection as hydrate(), operating on detached JSON. */
function projectCompiledDefinitionMetadata(input: ProductProcessWorkflowDefinition): ProductProcessWorkflowDefinition {
  const next = toPlainWorkflowValue(input);
  const materials = new Map(next.nodes.filter(node => node.kind !== 'PROCESS').map(node => [node.id, node]));
  next.nodes = next.nodes.map((node) => {
    if (node.kind === 'RAW_MATERIAL' && !String(node.data.skuId || '')) {
      const option = resolveRawMaterialByExactName(String(node.data.name || ''), rawMaterialOptions.value, bomRawMaterialIdList.value);
      if (option) Object.assign(node.data, {
        name: option.name,
        skuId: option.id,
        skuCode: option.code || option.id,
        baseUnit: workflowReportingUnit('RAW_MATERIAL', option.unit || String(node.data.baseUnit || 'kg')),
        bound: true,
      });
    }
    if (node.kind === 'PROCESS') {
      const data = node.data as ProcessNodeData;
      const projected = {
        ...data,
        ports: data.ports.map((port) => {
        const material = port.materialNodeId ? materials.get(port.materialNodeId) : undefined;
        return {
          ...port,
          materialName: String(material?.data.name || port.materialName || ''),
          skuId: String(material?.data.skuId || port.skuId || ''),
          materialKind: (material?.kind || port.materialKind) as ProcessPort['materialKind'],
          unit: String(material?.data.baseUnit || port.unit || ''),
        };
        }),
      };
      const reconciled = reconcileProcessPortQuantities(projected, unitCatalog.value);
      node.data = {
        ...reconciled,
        ports: [...reconciled.ports],
        conversionRule: { ...reconciled.conversionRule },
      } as ProcessNodeData;
    }
    return node;
  });
  return next;
}

/**
 * 长久方案确定性编译器 (#7 弃补丁): 把 LLM 的「语义规格」建成合法图, 复用 createProcessBranch /
 * createWorkProcess —— LLM 不产任何 node/edge/id, 图 100% 自洽, 不会再"整批被拒"。
 * MVP: 线性链 + 每步首产出 (多产出/分流 后续迭代)。工序匹配不到就现场创建 (复用 #13 逻辑);
 * 产出 SKU 先不自动建, 留待用户绑定 (安全)。
 */
async function compileWorkflowSpec(
  aiSpec: WorkflowSpec,
  identity: WorkflowIdentity,
  dryRun = false,
  commit = true,
): Promise<ProductProcessWorkflowDefinition | null> {
  // BP-38: 编译器从零建图。模型没写的投入/产出/入口原料先按当前画布补上,
  // 建完再把能对上号的旧字段(单位、辅料、物料绑定…)补回去 —— 没说的不动。
  const canvasBeforeCompile = currentDefinition();
  const spec = fillOmittedSpecFields(canvasBeforeCompile, aiSpec);
  const operationGeneration = loadGeneration;
  const canContinue = () => loadGeneration === operationGeneration
    && isLoadedIdentityCurrent(identity) && canApplyAiDraft.value;
  const steps = Array.isArray(spec.steps)
    ? spec.steps.filter((s) => s && (s.process || '').trim())
    : [];
  if (!steps.length) {
    if (!dryRun) ElMessage.warning('AI 规格里没有可用的工序步骤');
    return null;
  }
  // 缺口 20: 「牛肉猪肉 3:7」这类一开始就混投的原料, LLM 常把第二种放进 rawMaterials[1] 而不是首道工序的 inputs。
  // 只认 rawMaterials[0] 会把它整个丢掉(份额也跟着落空)—— 把多出来的入口原料并入第一道工序的额外投入。
  const entryExtras = (Array.isArray(spec.rawMaterials) ? spec.rawMaterials : []).slice(1)
    .map((n) => String(n || '').trim()).filter(Boolean);
  if (entryExtras.length > 0) {
    const first = steps[0];
    const already = new Set((first.inputs || []).map((n) => normProcessName(String(n || ''))));
    steps[0] = {
      ...first,
      inputs: [
        ...entryExtras.filter((n) => !already.has(normProcessName(n))),
        ...(first.inputs || []),
      ],
    };
  }

  // 1) 预解析每步工序 (匹配已有 / 现场创建), async 先做完再建图
  const resolved: WorkProcessItem[] = [];
  for (const step of steps) {
    const name = (step.process || '').trim();
    let wp = workProcessOptions.value.find((p) => normProcessName(p.processName || '') === normProcessName(name));
    if (!wp) {
      wp = workProcessOptions.value.find((p) => {
        const pn = normProcessName(p.processName || '');
        const q = normProcessName(name);
        return !!pn && !!q && (pn.includes(q) || q.includes(pn));
      });
    }
    if (!wp) {
      const outKind = step.outputs?.[0]?.kind === 'FINISHED_GOOD' ? 'FINISHED_GOOD' : 'SEMI_FINISHED';
      const processCategory = (step.processCategory || '').trim();
      if (!workProcessCategories.value.includes(processCategory)) {
        if (!dryRun) ElMessage.error(`工序「${name}」缺少有效类别，请先在工序管理中维护或在 AI 规格中选择已有类别`);
        return null;
      }
      if (dryRun) {
        wp = {
          id: `__pending__:${name}`,
          processName: name,
          defaultOutputMaterialKind: outKind,
        } as WorkProcessItem;
      }
      if (dryRun && wp) {
        resolved.push(wp);
        continue;
      }
      try {
        if (!canContinue()) return null;
        const resp = await createWorkProcess(identity.factoryId, {
          processName: name, processCategory,
          defaultOutputMaterialKind: outKind as WorkProcessItem['defaultOutputMaterialKind'],
          isActive: true,
        });
        if (!canContinue()) {
          ElMessage.warning({
            message: '工序目录创建期间画布身份或权限已变化，已停止后续创建；请重新审核剩余工序。',
            duration: 0,
            showClose: true,
          });
          return null;
        }
        if (resp.success && resp.data) {
          wp = resp.data;
          workProcessOptions.value = [resp.data, ...workProcessOptions.value];
        }
      } catch (error) {
        console.error('[compileWorkflowSpec] createWorkProcess failed', error);
      }
    }
    if (!wp) {
      if (!dryRun) ElMessage.error(`工序「${name}」无法匹配或创建，AI 建流程中止`);
      return null;
    }
    resolved.push(wp);
  }

  // The chat panel has already shown every change and received explicit confirmation.
  // Catalog creation above must only run after that confirmation; cancellation never enters here.
  // ⛔ 同上: 用户已经点过「生成并替换」, 再静默退出就是「AI 没起作用」的观感。
  if (!isLoadedIdentityCurrent(identity) || !canApplyAiDraft.value) {
    if (!dryRun) ElMessage.warning({
      message: '确认之后画布已经切换或变为不可编辑，本次没有生成任何工序，画布保持原样。请切回原产品重试。',
      duration: 0,
      showClose: true,
    });
    return null;
  }

  // 3) 确定性建图 (sync in mutate, 复用 createProcessBranch): 入口原料 → 逐步 工序+产出
  let autoBoundCount = 0;   // #5 自动绑定成功的产出 SKU 数
  let mergeInputCount = 0;  // #4 合流额外投入原料端口数
  // 阶段 4: 被类别闸/数值域拒掉的调味行。⛔ 不能静默丢 —— 用户会以为 AI 照做了。
  const seasoningRejections: string[] = [];
  // 缺口 20: 份额 / 回料 / CCP 里 AI 给得不合规或没说清的项(留作待确认), 同样不静默
  const specNotices: string[] = [];
  const processDatas: Array<ProcessNodeData & { kind: 'PROCESS' }> = [];
  const reworkNodeIdByName = new Map<string, string>();
  let compiledDefinition: ProductProcessWorkflowDefinition | null = null;
  let previewGraphSeed = 0;
  const nextCompileGraphId = () => (dryRun ? --previewGraphSeed : nextGraphIdSeed());
  const compileGraph = () => {
    const nodes: Node[] = [];
    const edges: Edge[] = [];
    const rawName = (spec.rawMaterials?.[0] || '入口原料').trim();
    const rawNode: Node = {
      id: `material:raw:${nextCompileGraphId()}`,
      type: 'material',
      position: { x: 32, y: 32 },
      data: { kind: 'RAW_MATERIAL', name: rawName, skuId: '', skuCode: '待绑定原料 SKU', bound: false, baseUnit: '' },
    };
    nodes.push(rawNode);
    let prevMaterial = serializeFlowNode(rawNode);
    steps.forEach((step, i) => {
      const currentProcesses = canvasBeforeCompile.nodes.filter(node => node.kind === 'PROCESS'
        && (node.data as ProcessNodeData).workProcessId === resolved[i].id);
      const existingProcess = currentProcesses.length === 1
        && resolved.filter(process => process.id === resolved[i].id).length === 1
        ? currentProcesses[0].data as ProcessNodeData
        : undefined;
      const branch = createProcessBranch({
        source: prevMaterial,
        workProcess: resolved[i],
        productTypeId: identity.productTypeId,
        productName: props.productName || identity.productTypeId,
        productUnit: finishedGoodSkuOptions.value.find((option) => option.id === identity.productTypeId)?.unit || '',
        timestamp: nextCompileGraphId(),
      });
      const outputs = Array.isArray(step.outputs) && step.outputs.length ? step.outputs : [{}];
      const isLastStep = i === steps.length - 1;
      // 首产出: 用规格覆盖 createProcessBranch 建的产出 Cell 名/kind
      const firstOut = outputs[0];
      const outData = { ...toPlainWorkflowValue(branch.outputNode.data) } as Record<string, unknown>;
      if (firstOut?.name) outData.name = firstOut.name;
      // 中链步骤的"续链产出"必须是半成品: 成品 Cell 无 output handle → 下游会断链, 且
      // createProcessBranch 会把成品 Cell 误绑成产品 SKU。只有末步产出才可为成品。
      if (!isLastStep) {
        outData.kind = 'SEMI_FINISHED';
        outData.skuId = '';
        outData.bound = false;
        outData.skuCode = '待选择或现场创建 SKU';
      } else if (firstOut?.kind === 'FINISHED_GOOD' || firstOut?.kind === 'SEMI_FINISHED') {
        outData.kind = firstOut.kind;
      }
      // #5 自动绑定产出 SKU: 按产出名在对应 kind 池里查唯一精确同名 (无/歧义则留待用户绑定, 防呆)。
      const firstKind = String(outData.kind || branch.outputNode.kind) === 'FINISHED_GOOD'
        ? 'FINISHED_GOOD' : 'SEMI_FINISHED';
      const firstSku = matchOutputSkuByName(outData.name as string, firstKind, outputSkuOptions.value);
      if (firstSku) {
        outData.kind = firstKind;
        outData.skuId = firstSku.id;
        outData.skuCode = firstSku.code || firstSku.id;
        outData.specification = firstSku.specification;
        outData.baseUnit = firstSku.unit || outData.baseUnit;
        outData.bound = true;
        autoBoundCount += 1;
      }
      const outputNode: Node = {
        id: branch.outputNode.id,
        type: 'material',
        position: branch.outputNode.position,
        data: { ...outData, kind: String(outData.kind || branch.outputNode.kind) },
      };
      // 收集 process 端口 (首产出端口来自 createProcessBranch, 多产出再追加)
      const processData = {
        ...toPlainWorkflowValue(branch.processNode.data),
        kind: branch.processNode.kind,
      } as ProcessNodeData & { kind: 'PROCESS' };
      const outputPortNames: Array<{ portId: string; name: string }> = [];
      const firstOutputPort = processData.ports.find(
        (port) => port.direction === 'OUTPUT' && port.materialNodeId === branch.outputNode.id,
      );
      if (firstOutputPort) {
        outputPortNames.push({
          portId: firstOutputPort.id,
          name: String(firstOut?.name || outData.name || ''),
        });
      }
      // #5 首产出若已自动绑定, 同步写工序 OUTPUT 端口 (端口↔物料一致, 同 bindOutputSku 语义)。
      if (firstSku) {
        const firstPort = processData.ports.find(
          (p) => p.direction === 'OUTPUT' && p.materialNodeId === branch.outputNode.id,
        );
        if (firstPort) {
          Object.assign(firstPort, {
            skuId: firstSku.id,
            materialName: firstSku.name,
            materialKind: firstKind,
            unit: firstSku.unit || firstPort.unit,
          });
        }
      }
      edges.push(...branch.edges.map((edge) => ({
        ...edge,
        markerEnd: MarkerType.ArrowClosed,
        style: { stroke: '#1b65a8', strokeWidth: 2 },
      })));
      // 多产出/分流: 其余产出各建一个物料 Cell + OUTPUT 端口 + 边 (复用 attachOutputBinding 端口结构)
      outputs.slice(1).forEach((extra, extraIdx) => {
        const kind = extra?.kind === 'FINISHED_GOOD' ? 'FINISHED_GOOD' : 'SEMI_FINISHED';
        const unit = extra?.unit || String(processData.outputUnit || '');
        const matId = `material:output:${nextCompileGraphId()}`;
        const portId = `output:${nextCompileGraphId()}`;
        // #5 分流产出同样尝试自动绑定 SKU (唯一精确同名; 否则留待用户绑定)。
        const extraSku = matchOutputSkuByName(extra?.name, kind, outputSkuOptions.value);
        if (extraSku) autoBoundCount += 1;
        if (extra?.rework === true && extra?.name) reworkNodeIdByName.set(normProcessName(extra.name), matId);
        nodes.push({
          id: matId,
          type: 'material',
          position: { x: outputNode.position.x, y: outputNode.position.y + (extraIdx + 1) * 160 },
          // 阶段 4: 规格里标了 byproduct 的分流产出建成副产 cell —— 与手工「+ 副产」同一形状
          // (kind 仍是产出类型, 只多一个 isByproduct 标记, 见 MaterialNodeData 的注释)。
          data: extraSku
            ? { kind, name: extraSku.name, skuId: extraSku.id, skuCode: extraSku.code || extraSku.id, specification: extraSku.specification, bound: true, baseUnit: extraSku.unit || unit, ...outputFlags(extra) }
            : { kind, name: extra?.name || `产出 ${extraIdx + 2}`, skuId: '', skuCode: '待选择或现场创建 SKU', bound: false, baseUnit: unit, ...outputFlags(extra) },
        });
        processData.ports = [
          ...processData.ports,
          {
            id: portId, direction: 'OUTPUT', materialNodeId: matId, materialKind: kind,
            unit: extraSku?.unit || unit,
            ...(extraSku ? { skuId: extraSku.id, materialName: extraSku.name } : {}),
            ordinal: processData.ports.filter((p) => p.direction === 'OUTPUT').length,
          },
        ];
        outputPortNames.push({
          portId,
          name: String(extra?.name || `产出 ${extraIdx + 2}`),
        });
        edges.push({
          ...flowEdge(branch.processNode.id, portId, matId, 'input'),
          markerEnd: MarkerType.ArrowClosed,
          style: { stroke: '#1b65a8', strokeWidth: 2 },
        });
      });
      // #4 合流 (N→1): 本步声明的额外投入原料 → 各建 RAW cell + INPUT 端口 + 边 (混批/拼装分装)。
      // 主链上游 (prevMaterial) 仍是首个 INPUT (createProcessBranch 已建), 这里只追加额外投入。
      const extraInputs = Array.isArray(step.inputs)
        ? step.inputs.map((s) => (s || '').trim()).filter(Boolean)
        : [];
      extraInputs.forEach((inName, inIdx) => {
        const rawId = `material:raw:${nextCompileGraphId()}`;
        const inPortId = `input:${nextCompileGraphId()}`;
        nodes.push({
          id: rawId,
          type: 'material',
          position: { x: branch.processNode.position.x - 220, y: branch.processNode.position.y + (inIdx + 1) * 140 },
          data: { kind: 'RAW_MATERIAL', name: inName, skuId: '', skuCode: '待绑定原料 SKU', bound: false, baseUnit: '' },
        });
        processData.ports = [
          ...processData.ports,
          {
            id: inPortId, direction: 'INPUT', materialNodeId: rawId, unit: '',
            ordinal: processData.ports.filter((p) => p.direction === 'INPUT').length,
          },
        ];
        edges.push({
          ...flowEdge(rawId, 'output', branch.processNode.id, inPortId),
          markerEnd: MarkerType.ArrowClosed,
          style: { stroke: '#1b65a8', strokeWidth: 2 },
        });
        mergeInputCount += 1;
      });
      // ── 缺口 20: 主料份额 / CCP 控制点 ─────────────────────────────────
      // 端口 → 物料名: 主链上游是第一个 INPUT 端口, 额外投入按追加顺序。
      const inputPortNames: Array<[string, string]> = [];
      const firstInput = processData.ports.find((p) => p.direction === 'INPUT');
      if (firstInput) inputPortNames.push([firstInput.id, String((prevMaterial.data as Record<string, unknown>).name || '')]);
      processData.ports.filter((p) => p.direction === 'INPUT' && p !== firstInput).forEach((p, k) => {
        inputPortNames.push([p.id, extraInputs[k] || '']);
      });
      const pendingMarks: Array<{ code: string; label: string }> = [];
      if (Array.isArray(step.inputShares) && step.inputShares.length) {
        const shareByPort = new Map<string, number>();
        step.inputShares.forEach((row) => {
          const rowName = String(row?.name || '').trim();
          const target = inputPortNames.find(([, n]) => normProcessName(n) === normProcessName(rowName));
          if (!target) {
            specNotices.push(`工序「${processData.processName}」的份额里「${rowName || '未命名'}」不是本工序的投入原料，已忽略`);
            return;
          }
          const percent = row?.percent;
          if (typeof percent === 'number' && Number.isFinite(percent) && percent > 0 && percent <= 100) {
            shareByPort.set(target[0], percent);
          } else {
            specNotices.push(`工序「${processData.processName}」原料「${rowName}」的份额没说清，已留作待确认`);
            pendingMarks.push({ code: `SHARE:${target[0]}`, label: `原料「${rowName}」的主料份额待确认（AI 没有给出有效数值）` });
          }
        });
        if (shareByPort.size) {
          processData.ports = processData.ports.map((p) => (shareByPort.has(p.id)
            ? { ...p, inputShareRatio: shareByPort.get(p.id)! } : p));
        }
      }
      const allocation = resolveWorkflowAiAllocation(
        step.costAllocationMethod,
        outputPortNames,
        (Array.isArray(step.outputs) ? step.outputs : []) as Array<{ name?: unknown; fixedCostShare?: unknown }>,
      );
      if (allocation.method && !(allocation.method === 'WEIGHT' && existingProcess
        && existingProcess.costAllocationMethod == null)) {
        processData.costAllocationMethod = allocation.method;
      }
      if (allocation.method === 'FIXED_RATIO' && Object.keys(allocation.shares).length) {
        processData.ports = processData.ports.map((port) => (
          Object.prototype.hasOwnProperty.call(allocation.shares, port.id)
            ? { ...port, fixedCostShare: allocation.shares[port.id] }
            : port
        ));
      }
      if (allocation.pending.length) {
        allocation.pending.forEach((notice) => {
          specNotices.push(`工序「${processData.processName}」${notice}`);
          pendingMarks.push({
            code: `COST_ALLOCATION:${processData.processName}:${pendingMarks.length}`,
            label: notice,
          });
        });
      }
      const ccpPoints = buildCcpPointsFromSpec(
        String(processData.processName), step.ccps, () => `ccp:${nextCompileGraphId()}`, specNotices);
      if (ccpPoints.length) (processData as Record<string, unknown>).ccpPoints = ccpPoints;
      const processParams = buildProcessParamsFromSpec(
        String(processData.processName), step.processParams, () => `param:${nextCompileGraphId()}`,
        specNotices, processParamsOf(existingProcess));
      if (processParams.length) (processData as Record<string, unknown>).processParams = processParams;
      if (pendingMarks.length) (processData as Record<string, unknown>).pendingConfirmations = pendingMarks;
      processDatas[i] = processData;
      // ── 阶段 4: 规格里的调味参数 ──────────────────────────────────────
      // ⛔ 与补丁路**同一套约束**。这条路的规格不经过后端 Tool, 后端那份 sanitize
      //    在这里一行都跑不到 —— 只改一条路就会留半个洞(设计定稿约束 5)。
      //    被丢弃的行不静默: 收进 seasoningRejections, 建完图一并告诉用户。
      const stepCategory = processData.processCategory;
      const acceptedSeasonings = (Array.isArray(step.seasonings) ? step.seasonings : [])
        .map((row) => {
          const name = String(row?.name || '').trim();
          if (!name) return null;
          if (!isValidDosagePerKgG(row?.dosagePerKgG)) {
            seasoningRejections.push(`「${name}」用量必须大于 0`);
            return null;
          }
          if (row?.subsequentPotRatio !== undefined) {
            if (!isValidSubsequentPotRatio(row.subsequentPotRatio)) {
              seasoningRejections.push(`「${name}」后续锅比例必须在 0–100 之间`);
              return null;
            }
            if (!allowsPotRatio(stepCategory)) {
              seasoningRejections.push(
                `工序「${processData.processName}」不是熟制类，不能配后续锅比例（「${name}」已跳过）`,
              );
              return null;
            }
          }
          return {
            materialName: name,
            dosagePerKgG: row.dosagePerKgG,
            ...(row.subsequentPotRatio !== undefined ? { subsequentPotRatio: row.subsequentPotRatio } : {}),
          };
        })
        .filter((row): row is NonNullable<typeof row> => row !== null);
      if (acceptedSeasonings.length > 0) {
        (processData as Record<string, unknown>).materialBindings = acceptedSeasonings;
      }
      if (step.injectionAmount !== undefined) {
        if (!isValidInjectionAmount(step.injectionAmount)) {
          seasoningRejections.push(`工序「${processData.processName}」的注射量必须大于 0`);
        } else if (!allowsInjection(stepCategory)) {
          seasoningRejections.push(`工序「${processData.processName}」不是注射类，不能配注射量`);
        } else {
          (processData as Record<string, unknown>).injectionAmount = step.injectionAmount;
        }
      }

      nodes.push({ id: branch.processNode.id, type: 'process', position: branch.processNode.position, data: processData });
      nodes.push(outputNode);
      // 主链沿首产出继续 (多产出的其余分支是终端支流)
      prevMaterial = serializeFlowNode(outputNode);
    });
    // ── 缺口 20: 回料规则(规则住在接收回料的工序上, 与手工配置同一个载体 reworkPolicy) ──
    steps.forEach((step, i) => {
      const target = processDatas[i];
      if (!target || !Array.isArray(step.reworkSources) || !step.reworkSources.length) return;
      const sources: Array<{ reworkNodeId: string; inputRatioPercent: number }> = [];
      const pending: Array<{ code: string; label: string }> = [];
      step.reworkSources.forEach((row) => {
        const outName = String(row?.output || '').trim();
        const reworkNodeId = reworkNodeIdByName.get(normProcessName(outName));
        if (!reworkNodeId) {
          specNotices.push(`工序「${target.processName}」要接的回料「${outName || '未命名'}」在流程里没有对应的回料产出，已忽略`);
          return;
        }
        const ratio = row?.inputRatioPercent;
        if (typeof ratio === 'number' && Number.isFinite(ratio) && ratio >= 0 && ratio <= 100) {
          if (!sources.some((x) => x.reworkNodeId === reworkNodeId)) sources.push({ reworkNodeId, inputRatioPercent: ratio });
        } else {
          specNotices.push(`工序「${target.processName}」接收回料「${outName}」的投入比例没说清，已留作待确认`);
          pending.push({ code: `REWORK:${reworkNodeId}`, label: `接收回料「${outName}」的投入比例待确认（AI 没有给出有效数值，请在回料 Cell 上配置）` });
        }
      });
      if (sources.length) (target as Record<string, unknown>).reworkPolicy = { sources };
      if (pending.length) {
        const prior = Array.isArray((target as Record<string, unknown>).pendingConfirmations)
          ? (target as Record<string, unknown>).pendingConfirmations as Array<{ code: string; label: string }> : [];
        (target as Record<string, unknown>).pendingConfirmations = [...prior, ...pending];
      }
    });
    if (dryRun || !commit) {
      const compiledNodes = nodes.map((node) => {
        const data = toPlainWorkflowValue(node.data || {}) as Record<string, unknown>;
        const kind = data.kind as ProductProcessNodeKind;
        delete data.kind;
        return { id: node.id, kind, position: snapPosition(node.position), data: data as ProductProcessWorkflowNode['data'] };
      });
      const compiledEdges = edges.map((edge) => ({
        id: edge.id, source: edge.source, sourceHandle: edge.sourceHandle || 'output',
        target: edge.target, targetHandle: edge.targetHandle || 'input',
      }));
      const kept = preserveExistingWorkflowValues(canvasBeforeCompile, projectCompiledDefinitionMetadata({
        ...currentDefinition(), nodes: compiledNodes, edges: compiledEdges,
      }));
      compiledDefinition = kept.definition;
      if (kept.preserved > 0) {
        specNotices.push(`清空 ${kept.preserved} 项现有配置（AI 没有给出这些值，如单位、辅料、物料绑定），已保留原值`);
      }
    } else {
      flowNodes.value = nodes;
      flowEdges.value = edges;
      compiledDefinition = currentDefinition();
    }
  };
  if (dryRun || !commit) compileGraph();
  else mutate(compileGraph);
  if (dryRun || !commit) {
    if (seasoningRejections.length > 0 || specNotices.length > 0) {
      workflowAiRejectionWarnings.value = [...seasoningRejections, ...specNotices];
    }
    return compiledDefinition;
  }
  await nextTick();
  await handleAutoLayout();
  const parts = [`已按 AI 描述生成 ${steps.length} 道工序流程`];
  if (mergeInputCount > 0) parts.push(`含 ${mergeInputCount} 处合流投入原料 (待绑定原料 SKU)`);
  if (autoBoundCount > 0) parts.push(`已自动绑定 ${autoBoundCount} 个产出 SKU`);
  parts.push('请检查并绑定剩余产出/原料 SKU 后保存');
  ElMessage.success(parts.join('，'));
  // ⛔ 被拒的调味行必须说出来。静默丢弃 = 用户以为 AI 照做了, 到扣料时才发现没配 ——
  //    那时已经排产了。用 warning 且 duration 0(不自动消失), 因为这条要被读到。
  if (seasoningRejections.length > 0) {
    ElMessage({
      type: 'warning',
      duration: 0,
      showClose: true,
      message: `以下调味配置未采纳（AI 给的值不符合规则）：${seasoningRejections.join('；')}`,
    });
  }
  if (specNotices.length > 0) {
    ElMessage({
      type: 'warning',
      duration: 0,
      showClose: true,
      message: `以下配置 AI 没说清或不符合规则，已忽略或留作「待确认」，补齐前不能发布：${specNotices.join('；')}`,
    });
  }
  return compiledDefinition;
}

function identitiesMatch(left: WorkflowIdentity, right: WorkflowIdentity): boolean {
  return left.factoryId === right.factoryId && left.productTypeId === right.productTypeId;
}

</script>

<style scoped>
/*
  融合附属的外壳不接鼠标 —— 它的布局盒压在 owner 顶部/底部, 而它本身是不可见的。
  ⛔ 只关外壳, 窄条自己必须照常可点(展开/收起、配置入口都在上面)。

  🔴 `!important` 在这里是**必须的**, 不是偷懒: vue-flow 把 `pointer-events: all`
  写成节点外壳的**行内样式**(实测 `style="…; pointer-events: all;"`), 行内压过任何
  样式表规则。第一版没加 important —— 类挂上了、选择器也命中了, 而 computed 值仍是
  `all`, 拖动照样被挡。⇒ 「类挂上没有 / CSS 命中没有 / 是不是被行内覆盖」是三件事,
  只量前两件会得出「修好了」。
*/
.workflow-canvas :deep(.vue-flow__node.wf-fused-attachment) { pointer-events: none !important; }
.workflow-canvas :deep(.vue-flow__node.wf-fused-attachment .fused-strip) { pointer-events: auto; }

/*
  §9 聚焦淡化。⛔ 只改 opacity —— 不从 DOM/拓扑里删除, 不改布局。
  `:deep` 是必须的: 类挂在 vue-flow 自己渲染的 .vue-flow__node 外壳上, 不在本组件的模板里。
*/
/*
 * 悬停配对信标 —— 数值取自已确认原型 `workflow-rework-prototype/index.html`:
 *   #canvas.pair-focus .node:not(.pair-active) { opacity:.22; filter:saturate(.38) }
 *   .node[data-pair].pair-active { box-shadow: 0 0 0 5px color-mix(--pair-color 32%) … }
 *
 * 🔴 owner 实测反馈「整体的样式，它的感受完全是不一样的」——
 * 差别不在压暗那一半(我原来有), 在**亮起**那一半(我原来没有):
 * 只压暗 = 整张图变灰; 压暗 + 同色描边环 + 抬层 = 「这两个是一对」。
 */
/*
 * 压暗强度取原型**悬停那一套**的数(`#canvas.rework-focus.rework-focus-ready`):
 *   .node { opacity:.1; filter:saturate(.35) }   .edge { opacity:.06 }
 * ⚠️ 我上一版取的是另一套机制(`pair-focus`)的 .22/.38 —— 压得不够狠,
 *    观感就退回「有点灰」而不是「只剩这一对」。
 */
.workflow-canvas :deep(.vue-flow__node.wf-focus-dim) {
  opacity: 0.1;
  filter: saturate(0.35);
  transition: opacity 140ms ease, filter 140ms ease;
  pointer-events: none;
}
.workflow-canvas :deep(.vue-flow__node.wf-pair-active) {
  z-index: 10;
  border-radius: 10px;
  box-shadow:
    0 0 0 5px color-mix(in srgb, var(--pair-color, var(--cs-primary)) 32%, transparent),
    0 12px 30px rgba(27, 101, 168, 0.2);
  transition: box-shadow 140ms ease;
}
/* 关系压暗时连线也让路 —— 否则线仍是满不透明, 把「只有这两个亮着」冲掉。 */
.workflow-canvas.is-pair-focus :deep(.vue-flow__edge) { opacity: 0.06; }

/*
 * 远端信标 —— 原型 `.node.pair-target-active` 的三件套。
 * 远端往往在画布另一头甚至屏幕外, 只给描边环用户根本不知道它亮了:
 *   ::before 一个浮标签说清「这是那一端」
 *   ::after  一个**脉冲**圆点, 余光里也能捕捉到
 * ⛔ 减少动效偏好下关掉脉冲(保留圆点) —— 它是提示, 不该变成困扰。
 */
.workflow-canvas :deep(.vue-flow__node.wf-pair-remote) {
  z-index: 11;
  border-radius: 10px;
  box-shadow:
    0 0 0 5px color-mix(in srgb, var(--pair-color, var(--cs-primary)) 32%, transparent),
    0 14px 34px rgba(27, 101, 168, 0.22);
}
.workflow-canvas :deep(.vue-flow__node.wf-pair-remote)::before {
  content: '远程关联目标';
  position: absolute; left: 8px; top: -25px; height: 20px;
  display: flex; align-items: center; padding: 0 8px;
  border-radius: 10px; color: #fff;
  background: var(--pair-color, var(--cs-primary));
  box-shadow: 0 3px 10px color-mix(in srgb, var(--pair-color, var(--cs-primary)) 28%, transparent);
  font-size: 12px; font-weight: 700; white-space: nowrap; pointer-events: none;
}
.workflow-canvas :deep(.vue-flow__node.wf-pair-remote)::after {
  content: ''; position: absolute; right: -8px; top: -8px;
  width: 14px; height: 14px; border-radius: 50%;
  border: 3px solid var(--pair-color, var(--cs-primary)); background: #fff; pointer-events: none;
}
@media (prefers-reduced-motion: no-preference) {
  .workflow-canvas :deep(.vue-flow__node.wf-pair-remote)::after {
    animation: wf-pair-beacon 1.25s ease-out infinite;
  }
}
@keyframes wf-pair-beacon {
  0% { box-shadow: 0 0 0 0 color-mix(in srgb, var(--pair-color, var(--cs-primary)) 44%, transparent); }
  70% { box-shadow: 0 0 0 13px transparent; }
  100% { box-shadow: 0 0 0 13px transparent; }
}
@media (prefers-reduced-motion: reduce) {
  .workflow-canvas :deep(.vue-flow__node.wf-pair-active) { transition: none; }
}
@media (prefers-reduced-motion: reduce) {
  .workflow-canvas :deep(.vue-flow__node.wf-focus-dim) { transition: none; }
}

/* 沉浸态: 铺满视口。⚠️ z-index 要压过侧边菜单与顶栏, 但低于 el-dialog/el-drawer(2000+)。 */
.workflow-editor.is-immersive {
  position: fixed; inset: 0;
  height: 100dvh;
  background: #fff;
  display: flex; flex-direction: column;
}
.workflow-editor.is-immersive .workflow-main { flex: 1; min-height: 0; }
/*
 * ⚠️ z-index 必须压过画布浮动工具条(24)和工具栏里的一切。
 * 2026-09-01 实测: z-index:5 时这个按钮**点不到** —— 它在模板里排在最前, 后面的
 * 兄弟元素盖住了它。而它是全屏态下**唯一**的鼠标出口(全屏盖住了导航),
 * 点不到 = 用户被关在里面。⛔ 这个层级不要往下调。
 */
.workflow-immersive-exit, .workflow-immersive-enter {
  height: 32px; padding: 0 12px; flex: none;
  border: 1px solid #dcdfe6; border-radius: 6px; background: rgba(255, 255, 255, 0.92);
  color: #49647e; font-size: 12px; font-weight: 600; cursor: pointer;
}
.workflow-immersive-exit:hover, .workflow-immersive-enter:hover {
  color: #1b65a8; border-color: #9dc6e8; background: #eef7ff;
}
.workflow-bom-alert, .workflow-validation-alert { margin: 0 12px 12px; }
/* 版本状态合并条 (2026-08-11) —— 取代原先纵向堆叠的 3 条 BOM 横幅 + 1 条工艺草稿横幅。
   折叠态一行, 展开才给细节; 画布上方从 ~140px 压到 ~32px。 */
.aux-owner-lead { margin: 0 0 12px; color: #667085; font-size: 13px; line-height: 1.6; }
.aux-owner-options { display: flex; flex-direction: column; gap: 10px; }
.byproduct-mark-search { margin: 12px 0 8px; }
.byproduct-mark-list { display: flex; flex-direction: column; gap: 4px; max-height: 300px; overflow-y: auto; }
.byproduct-mark-item { display: flex; height: auto; padding: 6px 4px; margin-right: 0; }
.byproduct-mark-empty { margin: 12px 0 0; color: var(--el-text-color-secondary); line-height: 1.6; }
.version-status-strip {
  margin: 4px 0 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-blank);
  font-size: 13px;
}
.version-status-strip.is-actionable { border-color: var(--el-color-warning-light-5); background: var(--el-color-warning-light-9); }
.version-status-summary {
  display: flex; align-items: center; gap: 10px; flex-wrap: wrap;
  width: 100%; padding: 6px 10px;
  background: none; border: 0; cursor: pointer; text-align: left;
  color: var(--el-text-color-regular); font: inherit;
}
.version-status-summary:focus-visible { outline: 2px solid var(--el-color-primary); outline-offset: -2px; }
.version-status-dot { width: 8px; height: 8px; border-radius: 50%; background: var(--el-color-info); flex: none; }
.is-actionable .version-status-dot { background: var(--el-color-warning); }
.version-chip {
  padding: 1px 8px; border-radius: 10px;
  background: var(--el-fill-color-light); color: var(--el-text-color-regular);
  white-space: nowrap;
}
.version-chip--move { background: var(--el-color-primary-light-9); color: var(--el-color-primary); }
.version-status-more { margin-left: auto; color: var(--el-color-primary); flex: none; }
.version-status-detail { padding: 2px 12px 10px 28px; border-top: 1px dashed var(--el-border-color-lighter); }
.version-status-row { margin: 6px 0; line-height: 1.6; color: var(--el-text-color-regular); }
.version-status-row strong { margin-right: 6px; color: var(--el-text-color-primary); }
.version-status-hint { margin: 8px 0 0; color: var(--el-text-color-secondary); line-height: 1.6; }

.workflow-validation-alert :deep(.el-alert__content) { width: 100%; }
.workflow-validation-alert :deep(.el-alert__description) {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
}
/* #8: 选中的边高亮 (提示可按 Delete 删除) + 连线中光标 */
.canvas-shell :deep(.vue-flow__edge.selected .vue-flow__edge-path) {
  stroke: #f56c6c !important;
  stroke-width: 4 !important;
  filter: drop-shadow(0 0 4px rgb(245 108 108 / 76%));
}
.canvas-shell :deep(.vue-flow__edge:not(.selected) .vue-flow__edge-path) {
  stroke: #1b65a8 !important;
  stroke-width: 2 !important;
  filter: none;
}
.canvas-shell :deep(.vue-flow__edge .vue-flow__edge-path) {
  transition: stroke 0.15s ease, stroke-width 0.15s ease, filter 0.15s ease;
}
/* 客户 Sheet 第 13 行「白底上找不到指针」: 必须写在 scoped 块里 —— scoped 会补
 * [data-v-xxxx], 权重压过 style.css 里的同名选择器(2026-08-19 实测, 那条全局规则
 * 从未生效)。光标图形本身只定义在 style.css 的 :root 变量里, 不在这儿复制一份。 */
/* VueFlow sets grab on the pane itself, so connection feedback must target it directly. */
.canvas-shell.is-connecting :deep(.vue-flow__pane) { cursor: var(--cretas-cursor-crosshair); }
.canvas-shell :deep(.vue-flow__node.wf-completeness-target) {
  outline: 3px solid #c96b16;
  outline-offset: 5px;
  border-radius: 12px;
  z-index: 12 !important;
}
/* #12b: 历史版本预览横幅 + 版本列表行 */
.version-preview-bar {
  position: absolute; top: 0; left: 0; right: 0; z-index: 30;
  display: flex; align-items: center; gap: 12px;
  padding: 8px 16px; background: #fdf6ec; border-bottom: 1px solid #f5dab1;
  font-size: 13px; color: #b88230;
}
.version-list { display: flex; flex-direction: column; gap: 8px; }
.version-row {
  display: grid; grid-template-columns: minmax(0, 1fr) auto; align-items: start; gap: 10px 12px;
  padding: 10px 12px; border: 1px solid #ebeef5; border-radius: 8px;
}
.version-meta { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.version-num { font-weight: 700; color: #1a2332; }
.version-time { font-size: 12px; color: #909399; }
.version-plan-list {
  grid-column: 1 / -1;
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding-top: 8px;
  border-top: 1px solid #edf2f7;
}
.version-plan-heading { color: #7a8599; font-size: 12px; }
.version-plan-row {
  display: grid;
  grid-template-columns: minmax(140px, 1fr) auto auto;
  align-items: center;
  gap: 8px;
}
.version-plan-number { color: #1a2332; font-weight: 600; overflow-wrap: anywhere; }
.version-plan-status { color: #7a8599; font-size: 12px; }
/* #9: 选中连线的浮动删除条 */
.edge-delete-bar {
  position: absolute;
  top: 12px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 20;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  background: #fff;
  border: 1px solid #f0d0d0;
  border-radius: 8px;
  box-shadow: 0 4px 16px rgba(0, 0, 0, 0.12);
  font-size: 13px;
  color: #606266;
}
.canvas-floating-tools {
  position: absolute; right: 60px; top: 12px; z-index: 24;
  display: flex; flex-direction: column; gap: 6px; padding: 6px; border: 1px solid #dce8f3;
  border-radius: 9px; background: rgb(255 255 255 / 92%);
  box-shadow: 0 4px 14px rgb(31 62 92 / 14%); backdrop-filter: blur(4px);
}
.canvas-tool-actions { display: flex; gap: 8px; }
.canvas-floating-tools.is-batch-selecting {
  border-color: var(--el-color-primary);
  box-shadow: 0 5px 18px rgb(64 158 255 / 22%);
}
.batch-selection-guide {
  display: grid; grid-template-columns: auto auto; align-items: center; gap: 2px 10px;
  padding: 7px 9px; border-radius: 6px; color: #39546f; background: #ecf5ff;
  font-size: 12px; line-height: 1.35;
}
.batch-selection-guide strong { color: #1b65a8; }
.batch-selection-shortcut { grid-column: 1 / -1; color: #60758a; }
.batch-selection-result {
  grid-column: 1 / -1; display: flex; align-items: center; justify-content: space-between; gap: 10px;
  padding-top: 4px; border-top: 1px solid rgb(64 158 255 / 20%);
}
.batch-selection-count { color: #1677c8; font-weight: 700; }

/* Workflow editor owns the remaining viewport and keeps the canvas full width. */
.workflow-editor {
  --workflow-editor-height: calc(100dvh - var(--header-height, 64px) - 156px);
  position: relative;
  display: block;
  height: max(360px, var(--workflow-editor-height));
  min-height: 0;
  max-height: none;
  overflow: hidden;
}
.workflow-main {
  width: 100%;
  min-width: 0;
  min-height: 0;
  height: 100%;
  overflow: hidden;
  display: flex;
  flex-direction: column;
}
/* 客户 2026-08-17:「+原料 cell 被挡住了」。
 *
 * 成因不是 z-index, 是 `justify-content: flex-end` + `flex-wrap: nowrap` 的
 * **溢出丢失**: 一行放不下时, 溢出发生在**行首**, 而 LTR 下 scrollLeft 不能为负,
 * 于是最左边那个按钮 —— 正好是「+ 原料 Cell」—— 既被 .toolbar-status 盖住,
 * 又滚不到。#2477 往 .toolbar-status 里加了「本图产出：…」标签之后必然触发。
 *
 * Chromium 实测 (1180px 编辑器宽度, 真 element-plus + 真 CSS):
 *   按钮 box left=293.72, 而它自己的滚动容器 left=572.56 —— 整个按钮在容器**外面** 278.84px
 *   scrollWidth/clientWidth = 596/596 ⇒ maxScrollLeft = 0 ⇒ **滚不过去**
 *   在按钮自己的中心点做 elementFromPoint → 命中 SPAN.el-tag__content
 *   也就是说「被挡住」是字面意义上的: 盖住它的就是那个标签
 *
 * 改法: 让工具栏允许换行。按钮换到第二行仍然可点, 而不是被推进一个够不到的负偏移。
 * ⛔ 不要用 z-index 修 —— 它压根不是层级问题, 提高层级只会让一个滚不到的按钮
 * 画在标签上面, 位置依旧在容器外。 */
.workflow-toolbar {
  position: sticky; top: 0; z-index: 40;
  display: flex; align-items: center; justify-content: space-between; gap: 8px;
  flex-wrap: wrap;
  min-height: 48px; padding: 6px 10px; border: 1px solid #edf2f7; border-radius: 10px 10px 0 0; background: #fff;
}
.toolbar-status, .toolbar-actions { display: flex; align-items: center; gap: 8px; min-width: 0; }
.toolbar-status { overflow: hidden; white-space: nowrap; flex: 1 1 320px; }
.toolbar-actions { flex-wrap: wrap; justify-content: flex-end; row-gap: 6px; padding-bottom: 1px; }
.disabled-action-tooltip { display: inline-flex; }
.dirty-status { color: #e6a23c; font-size: 12px; }
.saved-status { color: #67c23a; font-size: 12px; }
.stage-note { color: #7a8599; font-size: 11px; overflow: hidden; text-overflow: ellipsis; }
.canvas-shell {
  position: relative; flex: 1; min-height: 0; height: 0; overflow: hidden;
  border: 1px solid #dce8f3; border-top: none; border-radius: 0 0 10px 10px; background: #fbfdff;
}
.workflow-ai-dock {
  position: absolute;
  z-index: 26;
  left: 50%;
  bottom: 18px;
  width: min(820px, calc(100% - 96px));
  min-width: 0;
  transform: translateX(-50%);
  filter: drop-shadow(0 16px 32px rgb(31 62 92 / 16%));
}
.workflow-ai-dock.is-collapsed {
  width: max-content;
  max-width: calc(100% - 32px);
}
.workflow-ai-dock__header {
  width: max-content;
  max-width: calc(100% - 24px);
  min-height: 34px;
  margin: 0 auto 8px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 14px;
  padding: 3px 7px 3px 12px;
  border: 1px solid rgb(210 222 234 / 92%);
  border-radius: 999px;
  background: rgb(255 255 255 / 94%);
  box-shadow: 0 4px 14px rgb(31 62 92 / 10%);
  backdrop-filter: blur(12px);
}
.workflow-ai-dock__identity {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}
.workflow-ai-dock__spark {
  flex: 0 0 auto;
  color: var(--el-color-primary);
  font-size: 15px;
  line-height: 1;
}
.workflow-ai-dock__identity strong {
  flex: 0 0 auto;
  font-size: 12px;
}
.workflow-ai-dock__identity > span:last-child {
  color: var(--el-text-color-secondary);
  font-size: 12px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.workflow-ai-dock__composer {
  max-height: 210px;
  overflow: auto;
  border-radius: 18px;
}
.workflow-ai-dock__permission {
  margin: 0;
  padding: 10px 14px;
  background: var(--el-bg-color);
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
.workflow-ai-dock :deep(.work-process-ai-chat-panel) {
  width: 100%;
  border-color: rgb(196 211 226 / 92%);
  box-shadow: 0 10px 30px rgb(31 62 92 / 18%);
}
.workflow-canvas { width: 100%; height: 100%; min-height: 0; }
/* 同上: scoped 权重更高, 描边光标必须从这里给 (见 style.css :root 的变量定义)。 */
.workflow-canvas.is-batch-selecting :deep(.vue-flow__pane) { cursor: var(--cretas-cursor-crosshair); }
.workflow-canvas.is-batch-selecting :deep(.vue-flow__selection) {
  border: 2px dashed #1677ff;
  border-radius: 6px;
  background: rgb(64 158 255 / 18%);
  box-shadow: 0 0 0 1px rgb(255 255 255 / 88%) inset, 0 0 18px rgb(64 158 255 / 22%);
  animation: workflow-selection-pulse 0.85s ease-in-out infinite alternate;
}
.workflow-canvas.is-batch-selecting :deep(.vue-flow__node.selected > *) {
  border-radius: 10px;
  outline: 4px solid #1677ff;
  outline-offset: 4px;
  box-shadow: 0 0 0 9px rgb(64 158 255 / 22%), 0 0 28px 8px rgb(22 119 255 / 48%);
  filter: drop-shadow(0 0 8px rgb(22 119 255 / 80%)) drop-shadow(0 0 18px rgb(64 158 255 / 56%));
  animation: workflow-selected-cell-glow 1.2s ease-in-out infinite alternate;
}
/* 松开鼠标后 Vue Flow 默认会画一整块组合选区；隐藏它，只保留各 Cell 的边缘反馈。 */
.workflow-canvas.is-batch-selecting :deep(.vue-flow__nodesselection-rect) {
  border-color: transparent;
  background: transparent;
  box-shadow: none;
  pointer-events: none;
}
@keyframes workflow-selection-pulse {
  from { border-color: #1677ff; background: rgb(64 158 255 / 12%); }
  to { border-color: #69b1ff; background: rgb(64 158 255 / 24%); }
}
@keyframes workflow-selected-cell-glow {
  from {
    outline-color: var(--el-color-primary);
    box-shadow: 0 0 0 7px rgb(64 158 255 / 18%), 0 0 20px 5px rgb(22 119 255 / 38%);
    filter: drop-shadow(0 0 6px rgb(22 119 255 / 68%)) drop-shadow(0 0 13px rgb(64 158 255 / 44%));
  }
  to {
    outline-color: #006be6;
    box-shadow: 0 0 0 11px rgb(64 158 255 / 25%), 0 0 34px 10px rgb(22 119 255 / 58%);
    filter: drop-shadow(0 0 10px rgb(22 119 255 / 90%)) drop-shadow(0 0 22px rgb(64 158 255 / 66%));
  }
}
@media (prefers-reduced-motion: reduce) {
  .workflow-canvas.is-batch-selecting :deep(.vue-flow__selection),
  .workflow-canvas.is-batch-selecting :deep(.vue-flow__node.selected > *) { animation: none; }
}
.empty-canvas-action { position: absolute; inset: 0; display: grid; place-items: center; pointer-events: none; }
.empty-canvas-action :deep(.el-button) { pointer-events: auto; }
@media (max-width: 1180px) {
  .toolbar-status .stage-note { display: none; }
}
@media (max-width: 900px) {
  .workflow-editor { height: auto; max-height: none; overflow: visible; }
  .workflow-main { min-height: 480px; }
  .workflow-ai-dock {
    bottom: 12px;
    width: calc(100% - 28px);
  }
  .workflow-ai-dock.is-collapsed { width: max-content; }
  .workflow-ai-dock__header { max-width: 100%; }
  .canvas-shell :deep(.vue-flow__controls) { bottom: 126px; }
}
:deep(.vue-flow__edge-path) { stroke-linecap: round; }
:deep(.vue-flow__node) { border: 0; background: transparent; }

/* 新增原料 Cell 的关系弹窗 (原生 div, 见模板处的注释) */
.raw-input-mask {
  position: fixed;
  inset: 0;
  z-index: 2100;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(0, 0, 0, 0.45);
}
.raw-input-panel {
  width: min(520px, calc(100vw - 32px));
  padding: 20px 24px 16px;
  border-radius: 8px;
  background: var(--el-bg-color, #fff);
  box-shadow: 0 12px 32px rgba(0, 0, 0, 0.18);
}
.raw-input-title { margin: 0 0 16px; font-size: 16px; font-weight: 600; }
.raw-input-field { margin-bottom: 16px; }
.raw-input-label {
  display: block;
  margin-bottom: 8px;
  font-size: 13px;
  color: var(--el-text-color-regular, #606266);
}
.raw-input-modes { display: flex; gap: 8px; }
.raw-input-mode {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  padding: 7px 10px;
  border: 1px solid var(--el-border-color, #dcdfe6);
  border-radius: 4px;
  cursor: pointer;
  color: var(--el-text-color-regular, #606266);
  font-size: 13px;
}
.raw-input-mode.is-active {
  border-color: var(--el-color-primary, var(--cs-primary));
  color: var(--el-color-primary, var(--cs-primary));
  background: var(--el-color-primary-light-9, #ecf5ff);
}
.raw-input-relations { display: grid; gap: 8px; }
.raw-input-relation {
  display: grid;
  grid-template-columns: auto 1fr;
  grid-template-areas: 'radio title' '. hint';
  gap: 2px 8px;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color, #dcdfe6);
  border-radius: 6px;
  cursor: pointer;
}
.raw-input-relation.is-active {
  border-color: var(--el-color-primary, var(--cs-primary));
  background: var(--el-color-primary-light-9, #ecf5ff);
}
.raw-input-relation input { grid-area: radio; margin-top: 3px; }
.raw-input-relation-title { grid-area: title; font-size: 14px; font-weight: 500; }
.raw-input-relation-hint {
  grid-area: hint;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary, #909399);
}
.raw-input-actions { display: flex; justify-content: flex-end; gap: 12px; margin-top: 20px; }

/* -- 只读 BOM 明细抽屉 ------------------------------------------------------ */
.bom-detail-mask {
  position: fixed; inset: 0; z-index: 2100;
  width: 100%; height: 100%; max-width: none; max-height: none;
  padding: 0; margin: 0; border: 0;
  display: flex; justify-content: flex-end;
  background: rgba(0, 0, 0, 0.32);
}
.bom-detail-mask::backdrop { background: transparent; }
.bom-detail-panel {
  display: flex; flex-direction: column; gap: 12px;
  width: min(420px, 92vw); height: 100%; padding: 20px;
  background: #fff; box-shadow: -6px 0 24px rgba(0, 0, 0, 0.12);
  overflow-y: auto;
}
.bom-detail-head { display: flex; align-items: flex-start; gap: 12px; }
.bom-detail-head > div { flex: 1; min-width: 0; }
.bom-detail-eyebrow { color: #909399; font-size: 12px; }
.bom-detail-title { color: #303133; font-size: 17px; font-weight: 700; }
.bom-detail-subtitle { margin-top: 2px; color: #606266; font-size: 12px; }
.bom-detail-close {
  flex: 0 0 auto; width: 28px; height: 28px; border: none; border-radius: 6px;
  background: transparent; color: #909399; cursor: pointer; font-size: 14px;
}
.bom-detail-close:hover { background: #f2f3f5; color: #303133; }
.bom-detail-empty {
  padding: 14px; border: 1px dashed #dcdfe6; border-radius: 8px;
  color: #909399; font-size: 13px; text-align: center;
}
.bom-detail-rows { display: flex; flex-direction: column; gap: 6px; margin: 0; padding: 0; list-style: none; }
.bom-detail-row {
  display: grid; grid-template-columns: minmax(0, 1fr) auto auto;
  align-items: center; gap: 8px; padding: 8px 10px;
  border: 1px solid #ebeef5; border-radius: 8px; font-size: 13px;
}
/* 用户点的是哪一行 —— 抽屉里必须认得出来, 否则一行都定位不到就等于没带 rowId。 */
.bom-detail-row.is-focused { border-color: var(--el-color-primary); background: #ecf5ff; }
.bom-detail-row-name { color: #303133; font-weight: 600; min-width: 0; overflow-wrap: anywhere; white-space: normal; }
.bom-detail-row-markers { display: flex; gap: 4px; }
.bom-detail-marker {
  display: grid; place-items: center; width: 18px; height: 18px;
  border-radius: 5px; background: #f2f3f5; color: #606266; font-size: 11px;
}
.bom-detail-row-dosage { color: #303133; font-variant-numeric: tabular-nums; }
.bom-detail-row-hint { grid-column: 1 / -1; color: #909399; font-size: 12px; }
.bom-detail-scope {
  padding: 10px; border-radius: 8px; background: #f4f6f8;
  color: #606266; font-size: 12px; line-height: 1.6;
}
.bom-detail-foot { display: flex; align-items: center; justify-content: flex-end; gap: 12px; margin-top: auto; }
.bom-detail-readonly-hint { color: #909399; font-size: 12px; }
</style>

<!--
  沉浸(全屏)态的外框收起规则。

  ⚠️ 必须是**非 scoped**: 要动的是应用外壳(.app-header / 侧边菜单), 那些元素不在本组件里。
  ⚠️ 用 `body.workflow-immersive` 做开关, 组件卸载时移除 —— 否则离开本页后整个应用
     的顶栏和菜单会一直消失(那比不全屏糟糕得多)。
  ⛔ 不要改回「编辑器 position:fixed 盖上去」: 实测顶栏(z-index 99)会盖在
     z-index 9999 的编辑器上面(祖先栈上下文), 而画布宽度**仍然量出来 100%** ——
     一个只量尺寸就读不出来的缺陷。
-->
<style>
body.workflow-immersive .app-header { display: none !important; }
/*
 * 🔴 多标签栏也要收 —— owner 实测:「为什么还会有拖动标签的那个 label 啊」。
 * 全屏只收了顶栏和侧边菜单, 漏了 `nav.workspace-tabs`(带「拖动标签到右侧可同屏参考」
 * 那句分屏提示)。它悬在沉浸画布顶上, 属于**另一个语境**的东西:
 * 全屏的意思是「现在只干这一件事」, 而标签栏说的是「你还开着别的页面」。
 * ⇒ 一起收。⛔ 别只藏那句提示 —— 留下半条空标签栏更奇怪。
 */
body.workflow-immersive .workspace-tabs { display: none !important; }
/* The process hub is outside this editor; its tabs must not overlay the immersive canvas. */
body.workflow-immersive .process-config-hub > .hub-tabs > .el-tabs__header { display: none !important; }
body.workflow-immersive .app-sidebar,
body.workflow-immersive .app-layout > .el-aside,
body.workflow-immersive .el-aside { display: none !important; }
/* 页面自己的留白也一并收掉, 否则画布四周还会剩一圈灰底。 */
body.workflow-immersive .app-content,
body.workflow-immersive .page-container { padding: 0 !important; margin: 0 !important; }
body.workflow-immersive .workflow-viewport { padding: 0 !important; }
</style>
