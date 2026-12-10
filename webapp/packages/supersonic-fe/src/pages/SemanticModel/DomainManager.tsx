import React, { useEffect, useState } from 'react';
import { useParams, useModel } from '@umijs/max';
import DomainManagerTab from './components/DomainManagerTab';
import { toDomainList } from '@/pages/SemanticModel/utils';

type Props = Record<string, never>;

const DomainManager: React.FC<Props> = ({}) => {
  const defaultTabKey = 'overview';
  const params: any = useParams();
  const domainModel = useModel('SemanticModel.domainData');

  const { selectDomainId, setActiveMenuKey } = domainModel;
  const menuKey = params.menuKey ? params.menuKey : defaultTabKey;

  const [activeKey, setActiveKey] = useState<string>(menuKey);

  // 将 URL 中的 menuKey 同步到全局模型与本地激活态：切换领域（树节点点击）、面包屑回跳等场景只改 URL、
  // 不经过 onMenuChange；而 useState 初始值仅在挂载时生效，若不同步 activeKey，页签高亮会停留在旧页签、
  // 与面包屑展示的页签层不一致
  useEffect(() => {
    setActiveKey(menuKey);
    setActiveMenuKey(menuKey);
  }, [menuKey]);

  return (
    <DomainManagerTab
      activeKey={activeKey}
      onMenuChange={(menuKey) => {
        setActiveKey(menuKey);
        // 记录当前激活的页签 key，供 PageBreadcrumb 生成回跳层使用
        setActiveMenuKey(menuKey);
        toDomainList(selectDomainId!, menuKey);
      }}
    />
  );
};

export default DomainManager;
