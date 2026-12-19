/**
 * Modal dialog showing system information: cosign version, registry host,
 * and Trusted Artifact Signer endpoint URLs (TUF, Rekor, Fulcio).
 * Data is fetched from GET /api/info on open.
 */
import { useState, useEffect } from 'react';
import {
  Modal,
  ModalBody,
  ModalHeader,
  DescriptionList,
  DescriptionListGroup,
  DescriptionListTerm,
  DescriptionListDescription,
  Spinner,
} from '@patternfly/react-core';

interface Props {
  isOpen: boolean;
  onClose: () => void;
}

export function InfoModal({ isOpen, onClose }: Props) {
  const [info, setInfo] = useState<Record<string, string> | null>(null);
  const [loading, setLoading] = useState(false);

  useEffect(() => {
    if (isOpen && !info) {
      setLoading(true);
      fetch('/api/info')
        .then((res) => res.json())
        .then((data) => {
          setInfo(data);
          setLoading(false);
        })
        .catch(() => setLoading(false));
    }
  }, [isOpen, info]);

  return (
    <Modal isOpen={isOpen} onClose={onClose} variant="medium">
      <ModalHeader title="System Information" />
      <ModalBody>
        {loading ? (
          <Spinner aria-label="Loading info" />
        ) : info ? (
          <DescriptionList isHorizontal>
            <DescriptionListGroup>
              <DescriptionListTerm>Cosign Version</DescriptionListTerm>
              <DescriptionListDescription>
                <code>{info.cosignVersion}</code>
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>OCI Registry</DescriptionListTerm>
              <DescriptionListDescription>
                <code>{info.registry}</code>
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>TUF Mirror</DescriptionListTerm>
              <DescriptionListDescription>
                <a href={info.tufMirror} target="_blank" rel="noopener noreferrer">
                  {info.tufMirror}
                </a>
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Rekor Server</DescriptionListTerm>
              <DescriptionListDescription>
                <a href={info.rekorUrl} target="_blank" rel="noopener noreferrer">
                  {info.rekorUrl}
                </a>
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Fulcio Server</DescriptionListTerm>
              <DescriptionListDescription>
                <a href={info.fulcioUrl} target="_blank" rel="noopener noreferrer">
                  {info.fulcioUrl}
                </a>
              </DescriptionListDescription>
            </DescriptionListGroup>
            <DescriptionListGroup>
              <DescriptionListTerm>Rekor Search UI</DescriptionListTerm>
              <DescriptionListDescription>
                <a href={info.rekorUiUrl} target="_blank" rel="noopener noreferrer">
                  {info.rekorUiUrl}
                </a>
              </DescriptionListDescription>
            </DescriptionListGroup>
          </DescriptionList>
        ) : (
          <p>Failed to load system information.</p>
        )}
      </ModalBody>
    </Modal>
  );
}
