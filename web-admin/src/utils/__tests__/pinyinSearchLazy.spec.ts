import { afterEach, describe, expect, it, vi } from 'vitest';

// 每个用例都拿一份全新的 pinyinSearch 模块（含全新的加载缓存）
async function freshModule() {
  vi.resetModules();
  return import('../pinyinSearch');
}

afterEach(() => {
  vi.restoreAllMocks();
});

describe('pinyinSearch 懒加载', () => {
  it('未加载时中文原文照常命中，不触发加载也不报错', async () => {
    const mod = await freshModule();
    expect(mod.matchesTextOrPinyin('北京飞熊', '北京')).toBe(true);
    expect(mod.pinyinLoaded()).toBe(false);
  });

  it('首次用到拉丁字母搜索：等加载完成后全拼、首字母才命中', async () => {
    const mod = await freshModule();
    expect(mod.matchesTextOrPinyin('北京飞熊', 'bjfx')).toBe(false);
    await mod.ensurePinyin();
    expect(mod.pinyinLoaded()).toBe(true);
    expect(mod.matchesTextOrPinyin('北京飞熊', 'beijing')).toBe(true);
    expect(mod.matchesTextOrPinyin('北京飞熊', 'bjfx')).toBe(true);
    expect(mod.matchesTextOrPinyin('北京飞熊', 'zzz')).toBe(false);
  });

  it('加载失败：不吞错、状态可见，且下次调用重新尝试直到成功', async () => {
    const mod = await freshModule();
    let attempts = 0;
    mod.setPinyinLoaderForTest(async () => {
      attempts += 1;
      if (attempts === 1) throw new Error('chunk load failed');
      return { pinyin: ((_text: string, options?: { pattern?: string }) => (options?.pattern === 'first' ? 'b j f x' : 'bei jing fei xiong')) as never };
    });
    const consoleError = vi.spyOn(console, 'error').mockImplementation(() => {});
    await expect(mod.ensurePinyin()).rejects.toThrow('chunk load failed');
    expect(mod.pinyinLoaded()).toBe(false);
    expect(mod.pinyinLoadError.value).toBeInstanceOf(Error);
    expect(consoleError).toHaveBeenCalled();
    await mod.ensurePinyin();
    expect(attempts).toBe(2);
    expect(mod.pinyinLoadError.value).toBeUndefined();
    expect(mod.matchesTextOrPinyin('北京飞熊', 'bjfx')).toBe(true);
  });

  it('失败态下拉丁字母搜索不假装命中，也不抛到调用方', async () => {
    const mod = await freshModule();
    mod.setPinyinLoaderForTest(async () => { throw new Error('offline'); });
    vi.spyOn(console, 'error').mockImplementation(() => {});
    expect(mod.matchesTextOrPinyin('北京飞熊', 'bjfx')).toBe(false);
    await vi.waitFor(() => expect(mod.pinyinLoadError.value).toBeInstanceOf(Error));
    expect(mod.matchesTextOrPinyin('北京飞熊', '北京')).toBe(true);
  });

  it('并发的首次调用共用一次加载', async () => {
    const mod = await freshModule();
    let attempts = 0;
    mod.setPinyinLoaderForTest(async () => {
      attempts += 1;
      return { pinyin: (() => '') as never };
    });
    await Promise.all([mod.ensurePinyin(), mod.ensurePinyin(), mod.ensurePinyin()]);
    expect(attempts).toBe(1);
  });

  it('usePinyinFilter 展开下拉/输入时触发加载，加载完成后过滤结果自动更新', async () => {
    const mod = await freshModule();
    const items = [{ name: '北京飞熊' }, { name: '上海鲜达' }];
    const filter = mod.usePinyinFilter(() => items, (item) => [item.name]);
    filter.handleFilter('bjfx');
    expect(filter.filtered.value).toHaveLength(0);
    await mod.ensurePinyin();
    expect(filter.filtered.value.map((item) => item.name)).toEqual(['北京飞熊']);
  });
});
