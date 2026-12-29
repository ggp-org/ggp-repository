export type RepoId = 'base' | 'dresden' | 'stanford';
export type RepoFilter = 'all' | RepoId;

export interface GameMeta {
  gameName?: string;
  version?: number;
  numRoles?: number;
  roleNames?: string[];
  rulesheet?: string;
  stylesheet?: string;
  user_interface?: string;
  description?: string;
  curator?: string;
}

export interface GameRow extends GameMeta {
  repo: RepoId;
  key: string;
  matches?: number;
  skill?: number | null;
  rank?: number;
}

export interface CatalogResponse {
  total: number;
  withVisual: number;
  withUi: number;
  games: GameRow[];
}

export interface FullMatchJson {
  matchId?: string;
  gameMetaURL?: string;
  playerNamesFromHost?: string[];
  gameRoleNames?: string[];
  goalValues?: number[];
  isCompleted?: boolean;
  isAborted?: boolean;
  startTime?: number;
  states?: string[];
  moves?: string[][];
}

export interface SimilarGameItem {
  repo: RepoId;
  key: string;
  gameName: string;
  version: number;
  numRoles: number;
  hasStylesheet: boolean;
  hasHumanUi: boolean;
  score: number;
  reasons: string[];
}

export interface GameBundleResponse {
  repo: RepoId;
  key: string;
  meta: GameMeta;
  descriptionText?: string;
  rulesheetText?: string;
  stylesheetText?: string;
  similar?: SimilarGameItem[];
}
