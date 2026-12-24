import { memo, useCallback } from 'react';
import type React from 'react';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import type { FileChangeSummary } from '../../types';
import type { TrackingNotice } from '../../utils/sessionEditHistory';
import { openFile } from '../../utils/bridge';
import FileIcon from './FileIcon';

interface FileChangesListProps {
  fileChanges: FileChangeSummary[];
  trackingNotices?: TrackingNotice[];
  undoingFiles: Set<string>;
  isDiscardingAll: boolean;
  onShowDiff: (fileChange: FileChangeSummary) => void;
  onUndoClick: (fileChange: FileChangeSummary) => void;
  onDiscardAllClick: () => void;
  onKeepAllClick: () => void;
}

interface FileChangeRowProps {
  fileChange: FileChangeSummary;
  isUndoing: boolean;
  onOpen: (fileChange: FileChangeSummary) => void;
  onShowDiff: (fileChange: FileChangeSummary) => void;
  onUndo: (fileChange: FileChangeSummary) => void;
  t: TFunction;
}

const FileChangeRow = memo(({ fileChange, isUndoing, onOpen, onShowDiff, onUndo, t }: FileChangeRowProps) => {
  const status = String(fileChange.status || 'M');
  const statusClass = status === 'A' ? 'added' : 'modified';

  const handleOpen = useCallback(() => {
    onOpen(fileChange);
  }, [onOpen, fileChange]);

  const handleOpenKeyDown = useCallback((event: React.KeyboardEvent<HTMLButtonElement>) => {
    if (event.key === 'Enter' || event.key === ' ') {
      event.preventDefault();
      onOpen(fileChange);
    }
  }, [onOpen, fileChange]);

  const handleShowDiff = useCallback(() => {
    onShowDiff(fileChange);
  }, [onShowDiff, fileChange]);

  const handleUndo = useCallback(() => {
    onUndo(fileChange);
  }, [onUndo, fileChange]);

  return (
    <div className="file-change-item">
      {/* Status indicator (A/M) */}
      <span className={`file-change-status status-${statusClass}`}>
        {status}
      </span>

      {/* File icon */}
      <FileIcon filePath={fileChange.filePath} />

      {/* File name — keyboard accessible since it acts as a button */}
      <button
        type="button"
        className="file-change-name"
        onClick={handleOpen}
        onKeyDown={handleOpenKeyDown}
        title={fileChange.filePath}
      >
        {fileChange.fileName}
      </button>

      {/* Multiple agents in this session edited the same file */}
      {fileChange.multiAgent === true && (
        <span
          className="file-change-multi-agent"
          title={t('statusPanel.multiAgentEdited', {
            count: fileChange.agentIds?.length ?? 2,
          })}
        >
          <span className="codicon codicon-organization" aria-hidden />
          <span className="file-change-multi-agent-label">
            {t('statusPanel.multiAgentBadge')}
          </span>
        </span>
      )}

      {/* Use net session stats when the ledger can reconstruct the baseline. */}
      {(fileChange.additions > 0 || fileChange.deletions > 0) && (
        <span className="file-change-stats">
          {fileChange.additions > 0 && <span className="additions">+{fileChange.additions}</span>}
          {fileChange.deletions > 0 && <span className="deletions">-{fileChange.deletions}</span>}
        </span>
      )}

      {/* Actions */}
      <div className="file-change-actions">
        <button
          className="file-change-action-btn diff-btn"
          onClick={handleShowDiff}
          disabled={isUndoing}
          title={t('statusPanel.showDiff')}
        >
          <span className="codicon codicon-diff" />
        </button>
        <button
          className="file-change-action-btn undo-btn"
          onClick={handleUndo}
          title={fileChange.discardBlocked
            ? t(`statusPanel.discardBlocked.${fileChange.discardBlocked}`) : t('statusPanel.undoChanges')}
          disabled={isUndoing || fileChange.discardBlocked !== undefined}
        >
          {isUndoing ? (
            <span className="codicon codicon-loading codicon-modifier-spin" />
          ) : (
            <span className="codicon codicon-discard" />
          )}
        </button>
      </div>
    </div>
  );
});

FileChangeRow.displayName = 'FileChangeRow';

const FileChangesList = memo(({
  fileChanges,
  trackingNotices = [],
  undoingFiles,
  isDiscardingAll,
  onShowDiff,
  onUndoClick,
  onDiscardAllClick,
  onKeepAllClick,
}: FileChangesListProps) => {
  const { t } = useTranslation();

  const handleOpenFile = useCallback((fileChange: FileChangeSummary) => {
    openFile(fileChange.filePath, fileChange.lineStart, fileChange.lineEnd);
  }, []);

  const conflicted = fileChanges.some(file => file.discardBlocked === 'conflict');
  const notices = [...trackingNotices, ...conflicted ? ['conflict'] as const : []];
  const warnings = notices.length > 0 && (
    <ul className="file-changes-notices" role="status">
      {notices.map(notice => <li key={notice}>{t(`statusPanel.tracking.${notice}`)}</li>)}
    </ul>
  );

  if (fileChanges.length === 0) {
    return <>{warnings}<div className="status-panel-empty">{t('statusPanel.noFileChanges')}</div></>;
  }

  const hasPendingChanges = isDiscardingAll || fileChanges.some(file => undoingFiles.has(file.filePath));

  const discardAllBlocked = fileChanges.some(file => file.discardBlocked || file.batchDiscardBlocked);

  return (
    <div className="file-changes-container">
      {warnings}
      {/* Batch action buttons */}
      <div className="file-changes-actions-bar">
        <button
          className="file-changes-action-btn discard-all-btn"
          onClick={onDiscardAllClick}
          disabled={hasPendingChanges || discardAllBlocked}
          title={t('statusPanel.discardAll')}
        >
          {isDiscardingAll ? (
            <span className="codicon codicon-loading codicon-modifier-spin" />
          ) : (
            <span className="codicon codicon-trash" />
          )}
          <span>{t('statusPanel.discardAll')}</span>
        </button>
        <button
          className="file-changes-action-btn keep-all-btn"
          onClick={onKeepAllClick}
          disabled={hasPendingChanges || trackingNotices.includes('loading')}
          title={t('statusPanel.keepAll')}
        >
          <span className="codicon codicon-check-all" />
          <span>{t('statusPanel.keepAll')}</span>
        </button>
      </div>

      {/* File list */}
      <div className="file-changes-list">
        {fileChanges.map((fileChange) => (
          <FileChangeRow
            key={fileChange.filePath}
            fileChange={fileChange}
            isUndoing={isDiscardingAll || undoingFiles.has(fileChange.filePath)}
            onOpen={handleOpenFile}
            onShowDiff={onShowDiff}
            onUndo={onUndoClick}
            t={t}
          />
        ))}
      </div>
    </div>
  );
});

FileChangesList.displayName = 'FileChangesList';

export default FileChangesList;
