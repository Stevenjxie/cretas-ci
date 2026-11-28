package com.cretas.aims.config;

import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.RegexPatternTypeFilter;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionAttribute;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 扫出 com.cretas.aims 里每一个声明了非默认隔离级别的事务方法。供结构闸 {@link TransactionIsolationUnderOsivGuardTest}
 * 和真 PG 合约 {@code TransactionIsolationUnderOsivPostgresContractTest} 共用, 两边看的是同一份清单。
 *
 * <p>和 Spring 自己一样用 {@link AnnotationTransactionAttributeSource} 解析 (类级、接口级、元注解都算);
 * 接口、抽象类、条件装配的类都扫; 加载失败的类单独计数, 由调用方断言为 0, 不静默跳过。
 */
public final class TransactionIsolationSites {

    public record Site(Class<?> type, Method method, int isolation) {
        public String key() { return type.getSimpleName() + "#" + method.getName(); }
    }

    public record Scan(int typesScanned, List<String> loadFailures, List<Site> sites) {}

    private TransactionIsolationSites() {}

    public static Scan scan() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false) {
            @Override
            protected boolean isCandidateComponent(AnnotatedBeanDefinition beanDefinition) {
                return true; // 接口、抽象类、内部类也要看
            }
        };
        scanner.addIncludeFilter(new RegexPatternTypeFilter(Pattern.compile(".*")));
        var attributes = new AnnotationTransactionAttributeSource(false);
        List<String> failures = new ArrayList<>();
        List<Site> sites = new ArrayList<>();
        int scanned = 0;
        ClassLoader loader = TransactionIsolationSites.class.getClassLoader();
        for (var candidate : scanner.findCandidateComponents("com.cretas.aims")) {
            String name = candidate.getBeanClassName();
            Class<?> type;
            Method[] methods;
            try {
                type = Class.forName(name, false, loader);
                methods = type.getDeclaredMethods();
            } catch (Throwable e) {
                failures.add(name + ": " + e);
                continue;
            }
            scanned++;
            for (Method method : methods) {
                if (method.isSynthetic() || method.isBridge() || Modifier.isPrivate(method.getModifiers())
                        || Modifier.isStatic(method.getModifiers())) continue;
                TransactionAttribute attribute;
                try {
                    attribute = attributes.getTransactionAttribute(method, type);
                } catch (Throwable e) {
                    failures.add(name + "#" + method.getName() + ": " + e);
                    continue;
                }
                if (attribute != null && attribute.getIsolationLevel() != TransactionDefinition.ISOLATION_DEFAULT) {
                    sites.add(new Site(type, method, attribute.getIsolationLevel()));
                }
            }
        }
        sites.sort(Comparator.comparing(Site::key));
        return new Scan(scanned, List.copyOf(failures), List.copyOf(sites));
    }
}
