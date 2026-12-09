package com.cretas.aims.service.simulator;

import com.cretas.aims.dto.scale.SimulatorStatus;
import com.cretas.aims.dto.scale.VirtualScaleConfig;

import java.math.BigDecimal;
import java.util.List;

/**
 * 虚拟秤模拟器接口
 * 用于无硬件开发和测试场景，模拟电子秤的称重过程
 *
 * 功能特性:
 * - 支持多种协议格式生成数据帧 (ASCII_FIXED, HEX_FIXED, MODBUS_RTU)
 * - 可配置波动->稳定的称重过程模拟
 * - 支持同时运行多个虚拟秤实例
 * - 线程安全设计
 *
 * <p>工厂隔离 (NP-SCALE-1209-R2 / B261): 所有方法都带 factoryId。协议只认本厂私有或全局
 * (factoryId 为空) 协议; 模拟器实例归属启动它的工厂, 别厂按实例 ID 查看/操作一律当作不存在。
 * factoryId 为空直接拒绝 (fail-closed)。
 *
 * @author Cretas Team
 * @since 2026-01-04
 */
public interface VirtualScaleSimulator {

    /**
     * 启动虚拟秤模拟器
     *
     * @param factoryId  调用方工厂ID
     * @param protocolId 协议ID
     * @param config     模拟器配置
     * @return 模拟器唯一标识ID
     * @throws IllegalArgumentException 如果协议不存在/不属于本厂/未启用或配置无效
     */
    String startSimulator(String factoryId, String protocolId, VirtualScaleConfig config);

    /**
     * 停止本厂的模拟器
     *
     * @throws IllegalArgumentException 如果本厂不存在该模拟器
     */
    void stopSimulator(String factoryId, String simulatorId);

    /**
     * 暂停本厂的模拟器
     */
    void pauseSimulator(String factoryId, String simulatorId);

    /**
     * 恢复本厂的模拟器
     */
    void resumeSimulator(String factoryId, String simulatorId);

    /**
     * 获取本厂运行中的模拟器列表
     */
    List<SimulatorStatus> getRunningSimulators(String factoryId);

    /**
     * 获取本厂指定模拟器的状态
     *
     * @return 模拟器状态，本厂不存在则返回null
     */
    SimulatorStatus getSimulatorStatus(String factoryId, String simulatorId);

    /**
     * 发送模拟称重数据
     * 根据配置的协议生成并返回数据帧
     */
    byte[] sendWeight(String factoryId, String simulatorId, BigDecimal weight, boolean stable);

    /**
     * 模拟完整称重过程 (波动 -> 稳定), 异步执行
     */
    void simulateWeighingProcess(String factoryId, String simulatorId, BigDecimal targetWeight);

    /**
     * 模拟完整称重过程 (波动 -> 稳定), 同步执行，返回所有生成的数据帧
     */
    List<byte[]> simulateWeighingProcessSync(String factoryId, String simulatorId, BigDecimal targetWeight);

    /**
     * 生成指定协议格式的数据帧 (不需要启动模拟器)
     *
     * @param factoryId  调用方工厂ID
     * @param protocolId 协议ID (须为本厂私有或全局协议)
     * @param weight     重量值
     * @param unit       单位 (kg, g, lb, oz)
     * @param stable     是否稳定
     */
    byte[] generateFrame(String factoryId, String protocolId, BigDecimal weight, String unit, boolean stable);

    /**
     * 批量生成测试数据
     */
    List<byte[]> generateTestDataset(String factoryId, String protocolId, int count);

    /**
     * 批量生成测试数据 (指定重量范围)
     */
    List<byte[]> generateTestDataset(String factoryId, String protocolId, int count, BigDecimal minWeight, BigDecimal maxWeight);

    /**
     * 获取数据帧的16进制字符串表示
     */
    String frameToHex(byte[] frame);

    /**
     * 检查本厂模拟器是否正在运行
     */
    boolean isRunning(String factoryId, String simulatorId);

    /**
     * 停止本厂所有模拟器
     *
     * @return 实际停止的数量
     */
    int stopAllSimulators(String factoryId);

    /**
     * 获取本厂活跃模拟器数量
     */
    int getActiveSimulatorCount(String factoryId);
}
