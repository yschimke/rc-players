//! Experimental Remote Compose (`.rc`) player built natively on Zed's GPUI framework.

pub mod canvas;
pub mod decoder;
pub mod dump;
pub mod expr;
pub mod model;
pub mod state;
pub mod view;
pub mod wire;
pub mod workbench;

pub use decoder::decode_document;
pub use dump::dump_document;
pub use model::RcDocument;
pub use state::{RcDocumentState, RcFrameSnapshot, RcHostEvent, RcThemeMode};
pub use view::RcPlayerView;
pub use workbench::{LoadedRcDoc, RcWorkbenchView, WorkbenchPalette, bind_default_keys};
